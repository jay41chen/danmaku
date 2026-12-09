package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.remote.realtime.ServerFrame
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.scan
import javax.inject.Inject

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
    private val roomEventSource: RoomEventSource,
) : MessageRepository {

    // 從 send() 到所有正在 collect roomMessages 的人的管道（單純 pub/sub）；只會 emit Sent 事件。
    // 沒有訂閱者時事件直接丟掉，所以 roomMessages 要先訂閱再抓歷史；
    // 這也要求 repository 是 singleton，send 與 roomMessages 才會共用同一條管道
    private val localSends = MutableSharedFlow<MessageEvent>()

    /**
     * 房間頁的訊息 list：collect 後先拿到歷史，之後自己每送出成功一則、或 WebSocket 收到事件，就再拿到一次更新後的完整 list。
     * WebSocket 事件：別人的新訊息會加進來、被封鎖的使用者的訊息會被移除、（重新）加入房間時會再抓一次歷史合併；其他事件目前忽略。
     * 每個 collector 各自有一份 list（cold flow）；ViewModel 停止 collect（離開房間）時這份 list 就丟掉，不用手動清。
     *
     * @param publicId 房間的 public id；只收這間房的送出事件與 WebSocket 事件。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道。用來忽略「關於自己」的 user_hidden（見 [realtimeEvents]）。
     * @return Success(依 id 由小到大的完整 list，每次變動 emit 一次) / NotFound（房間不存在）/ Failure（抓歷史失敗）。
     * @see MessageRepositoryImplTest roomMessages_* 的情境
     */
    override fun roomMessages(publicId: String, selfId: Long?): Flow<RoomMessagesResult> {
        // 源頭 1：自己送出成功的事件（整個 app 共用一條）
        val local = localSends
            // 訂閱 localSends 生效之後才抓歷史，結果插在最前面；用 onSubscription 不用 onStart：onStart 在訂閱之前跑，抓歷史期間 send() 的事件沒有訂閱者會直接丟掉（Q842）
            .onSubscription { emit(historyEvent(publicId)) }
            // localSends 是整個 app 共用的，別間房的 Sent 也會流過來（例如在別間房送出、POST 還沒回來就換到這間房），只留這間房的；
            // Received / UserHidden 不會經過這裡（它們來自 realtime），新增走 localSends 的事件種類時要加進這裡，沒加會被擋掉
            .filter { event -> event is MessageEvent.HistoryLoaded || event is MessageEvent.HistoryFailed || (event is MessageEvent.Sent && event.publicId == publicId) }
        // 源頭 2：WebSocket 事件
        val remote = realtimeEvents(publicId, selfId)
        // 兩個獨立的來源合流。同一則訊息從兩邊各來一次只會留一份（mergeMessages 依 id 去重）；
        // 但兩邊之間沒有先後保證：第一次抓歷史期間收到的 UserHidden 可能被晚回來的歷史蓋回、還沒有 list 時收到的 Received 會被忽略（known issue）
        // 同一條 remote 流裡才有順序保證（見 realtimeEvents 的 JoinOk）
        return merge(local, remote)
            // 每個事件依 applyMessageEvent 算出新的 list；初始值 null = 歷史還沒回來、沒有東西可顯示（不能先 emit 空的 Success）；型別要寫明，否則從 null 會推成 Nothing?
            .scan<MessageEvent, RoomMessagesResult?>(null) { prev, event ->
                applyMessageEvent(
                    prev,
                    event,
                )
            }
            // 丟掉 scan 先發出的初始值 null；用 filterNotNull 不用 filter { it != null }：後者不會把型別變成非 null
            .filterNotNull()
    }

    /**
     * 把這間房的 WebSocket frame 轉成 [MessageEvent]：房間畫面的 list 要套用的就轉成事件，不需要的就不發出。
     * 由 [roomMessages] 呼叫，結果和 localSends 的事件 merge 在一起。collect 期間會一直訂閱 [roomEventSource]（連線因此保持開著）。
     *
     * @param publicId 房間的 public id；傳給 [roomEventSource] 訂閱這間房。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道（此時沒有任何 user_hidden 會被當成關於自己）。
     * @return 要套用到 list 的事件；沒有對應事件的 frame 不發出任何東西。
     */
    private fun realtimeEvents(publicId: String, selfId: Long?): Flow<MessageEvent> {
        val eventFlow = roomEventSource.roomEvents(publicId).map { event ->
            // 不用 else：server 新增 frame 種類時這裡會編譯失敗，逼人決定新 frame 要不要進 list
            when (event) {
                // open 到 join_ok（server 完成訂閱）之間的訊息可能漏掉，所以 join_ok 後補抓一次歷史；重疊的部分由 mergeMessages 依 id 去重
                // 在這條流裡依序抓（不另開 coroutine）：抓歷史時後面的 frame 排隊等，ban 之前送出的 GET 帶回的訊息先套用、排在後面的 UserHidden 再把它移除（Q852）；代價是 GET 慢時 frame 會塞在 shareIn 的 buffer
                is ServerFrame.JoinOk -> historyEvent(publicId)

                is ServerFrame.NewMessage -> MessageEvent.Received(event.message)
                // shadow-ban：server 不把 user_hidden 發給本人，但認人靠連線的 auth；auth 被拒、降成訪客的連線認不出是誰，本人也會收到
                // 照做的話自己的彈幕會從自己畫面上消失、看出被 ban，所以 client 再擋一次
                is ServerFrame.UserHidden -> {
                    if (event.userId != selfId) {
                        MessageEvent.UserHidden(event.userId)
                    } else {
                        null
                    }
                }

                // Resync 先不處理：要照 web 延遲 2.5 秒＋隨機 0–2 秒、合併多個再抓，跟重連一起在 B3 做；其他 frame 跟訊息 list 無關
                ServerFrame.AuthOk,
                is ServerFrame.LeaveOk,
                is ServerFrame.Resync,
                is ServerFrame.Other,
                is ServerFrame.Error -> null
            }
        }.filterNotNull()
        return eventFlow
    }

    // 抓歷史並包成事件（roomMessages 剛訂閱時、以及 WebSocket JoinOk 時共用）：成功 → HistoryLoaded，NotFound / Failure → HistoryFailed
    private suspend fun historyEvent(publicId: String): MessageEvent =
        when (val result = history(publicId = publicId)) {
            is RoomMessagesResult.Failure,
            RoomMessagesResult.NotFound -> MessageEvent.HistoryFailed(result)

            is RoomMessagesResult.Success -> MessageEvent.HistoryLoaded(result.messages)
        }

    // 歷史訊息（只給 roomMessages 與測試用，不是 domain 介面的一部分）：保留 server 的順序（新的在前）；404 room_not_found 轉成 NotFound，其他失敗原樣帶上去
    internal suspend fun history(publicId: String): RoomMessagesResult {
        return when (val result = remoteSource.history(publicId)) {
            is ApiResult.Success -> RoomMessagesResult.Success(result.value.map { it.toMessage() })
            is ApiResult.Failure -> {
                val error = result.error
                if (error is ApiError.Other && error.code == "room_not_found") {
                    RoomMessagesResult.NotFound
                } else {
                    RoomMessagesResult.Failure(error)
                }
            }
        }
    }

    // 發送訊息：content 原樣送出（不 trim）；規則見 MessageRepositoryImplTest 開頭的表格
    override suspend fun send(publicId: String, content: String): SendMessageResult {
        return when (val result = remoteSource.send(publicId, SendMessageRequest(content))) {
            is ApiResult.Success -> {
                val msg = result.value.toMessage()
                // 讓正在看這間房的 roomMessages 加上這則；用 emit 不用 tryEmit：沒有 buffer 時有訂閱者 tryEmit 會回 false、事件丟掉（Q843 追加題）
                localSends.emit(MessageEvent.Sent(publicId, msg))
                SendMessageResult.Success(msg)
            }

            is ApiResult.Failure -> result.error.toSendMessageResult()
        }
    }

    // 共用錯誤轉成 send 的結果；特有的是 content_* 開頭與 room_not_found 的 code，以及 RateLimited
    private fun ApiError.toSendMessageResult(): SendMessageResult.Error = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code?.startsWith("content_") == true) {
                SendMessageResult.InvalidContent(code)
            } else if (code == "room_not_found") {
                SendMessageResult.RoomNotFound
            } else {
                SendMessageResult.Failure(this)
            }
        }

        is ApiError.RateLimited -> SendMessageResult.RateLimited(retryAfterSeconds)
        else -> SendMessageResult.Failure(this)
    }
}
