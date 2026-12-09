package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.remote.realtime.ServerFrame
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
    private val roomEventSource: RoomEventSource,
    private val config: RealtimeConfig,
) : MessageRepository {

    // 從 send() 到所有正在 collect roomMessages 的人的管道（單純 pub/sub）；只會 emit Sent 事件。
    // 沒有訂閱者時事件直接丟掉，所以 roomMessages 要先訂閱再抓歷史；
    // 這也要求 repository 是 singleton，send 與 roomMessages 才會共用同一條管道
    private val localSends = MutableSharedFlow<MessageEvent>()

    /**
     * 房間頁的訊息 list：collect 後先拿到歷史，之後自己每送出成功一則、或 WebSocket 收到事件，就再拿到一次更新後的完整 list。
     * WebSocket 事件：別人的新訊息會加進來、被封鎖的使用者的訊息會被移除、（重新）加入房間時會再抓一次歷史合併；resync 會延遲（2.5 秒＋隨機 0–2 秒）、合併後再抓一次歷史合併；其他事件忽略。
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
        // 兩邊之間仍沒有先後保證，但 reducer 不再依賴順序（被隱藏的使用者會被記住、list 出現之前的訊息先放在 pending），所以以前的 known issue 沒有了
        return merge(local, remote)
            // 每個事件依 applyMessageEvent 算出新的狀態；Initial 的 result 是 null = 歷史還沒回來、沒有東西可顯示（不能先 emit 空的 Success）
            .scan(RoomMessagesState.Initial) { state, event -> applyMessageEvent(state, event) }
            // 丟掉還沒有 list 的狀態（scan 先發出的初始值、以及 list 出現前收到訊息的狀態）；mapNotNull 取出非 null 的 result
            .mapNotNull { state -> state.result }
    }

    /**
     * 把這間房的 WebSocket frame 轉成 [MessageEvent]：房間畫面的 list 要套用的就轉成事件，不需要的就不發出。
     * 由 [roomMessages] 呼叫，結果和 localSends 的事件 merge 在一起。collect 期間會一直訂閱 [roomEventSource]（連線因此保持開著）。
     *
     * @param publicId 房間的 public id；傳給 [roomEventSource] 訂閱這間房，也是補抓歷史的房間。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道（此時沒有任何 user_hidden 會被當成關於自己）。
     * @return 要套用到 list 的事件；沒有對應事件的 frame 不發出任何東西。
     */
    private fun realtimeEvents(publicId: String, selfId: Long?): Flow<MessageEvent> {
        // 為什麼用 channelFlow 而不是 map：JoinOk / Resync 的輸出（歷史）要等 GET（Resync 還要先 delay）才拿得到，
        // 這段時間其他 frame 要照常往下送；map 只有一個 coroutine、lambda 的回傳值就是唯一的輸出，在 lambda 裡等就會卡住後面所有 frame。
        // channelFlow 提供一個 channel（出口：send 放進去、下游從裡面拿，多個 coroutine 同時 send 也安全）
        // ＋一個 CoroutineScope（可以 launch 子 coroutine，和主迴圈同時跑、共用同一個 send）。
        // collector 取消時整個 scope 取消（還在 delay / GET 的子 coroutine 一起取消）；上游結束時會等子 coroutine 跑完才結束
        val flow = channelFlow {
            // 代表「已排定 resync 抓取、但還沒開始 GET」；要跨好幾個 frame 共用，所以放在 collect 外面。
            // 用 AtomicBoolean + compareAndSet 而不是普通 var：主迴圈和子 coroutine 都會讀寫它，
            // 現在 collect 在 viewModelScope（主執行緒）上剛好安全，但那是依賴呼叫者的 dispatcher；
            // 中間有人加 flowOn 換成多執行緒時，普通 var 可能卡在 true、之後的 resync 全被忽略且不會報錯。
            // compareAndSet 把「檢查是 false」和「設成 true」合成一步
            val resyncScheduled = AtomicBoolean(false)

            roomEventSource.roomEvents(publicId)
                // collect 的 lambda 回傳值沒人接，輸出只能靠 send；
                // 這裡的 send 是 channelFlow 的（放進這個 Flow 的輸出），不是 repository 的 send()（那個是 POST 發彈幕）
                .collect { serverFrame ->
                    when (serverFrame) {
                        is ServerFrame.JoinOk -> {
                            // open 到 join_ok（server 完成訂閱）之間的訊息可能漏掉，所以 join_ok 後補抓；
                            // 用 launch 另開 coroutine 抓，後面的 frame 不必等 GET。
                            // 以前（ADR 0030 / Q852）是在同一條流裡依序抓來保證順序，現在不需要：
                            // applyMessageEvent 跟事件順序無關（記住被隱藏的人、list 出現前的訊息放 pending），GET 跟後面的 frame 誰先到都一樣
                            launch {
                                send(historyEvent(publicId))
                            }
                        }

                        is ServerFrame.Resync -> {
                            // resync 代表 server 的 PubSub 重建或 Redis 重連過，這段空窗的訊息不會補推，要自己抓歷史；
                            // Redis 恢復後每個觀眾約 2.5 秒內會收到 3 個左右的 resync，已排定還沒開始的就合併成一次（compareAndSet 失敗 = 直接忽略）
                            if (resyncScheduled.compareAndSet(false, true)) {
                                launch {
                                    // 正式值 2.5 秒＋隨機 0–2 秒（RealtimeModule）：固定的部分讓陸續到的 resync 合併，
                                    // 隨機的部分把同房觀眾的 GET 攤開；同 web client/src/realtime/connection.ts
                                    delay(config.resyncDelayMillis().milliseconds)
                                    // 延遲結束、GET 開始前就放行：GET 送出後才到的 resync 代表新的空窗，server 已經處理過的這次 GET 涵蓋不到，
                                    // 要再排一次（web 同規則，connection.ts:266-271「撈取已經開始的不算」）。
                                    // GET 很慢時可能同時有兩個 GET 在路上，無害：合併依 id 取聯集、被隱藏者由名單擋掉；要 GET 超過延遲時間（≥2.5 秒）才會重疊
                                    resyncScheduled.set(false)
                                    send(historyEvent(publicId))
                                }
                            }
                        }

                        is ServerFrame.NewMessage -> {
                            send(MessageEvent.Received(serverFrame.message))
                        }

                        is ServerFrame.UserHidden -> {
                            // shadow-ban 時 server 不把 user_hidden 發給本人，但認人靠連線的 auth；
                            // auth 被拒降成訪客的連線認不出是誰，本人也會收到，照做的話自己的彈幕會消失、看出被 ban，所以 client 再擋一次
                            if (serverFrame.userId == selfId) {
                                return@collect
                            }
                            send(MessageEvent.UserHidden(serverFrame.userId))
                        }

                        // 這些 frame 跟訊息 list 無關；when 不寫 else：server 新增 frame 種類時這裡會編譯失敗，逼人決定新 frame 要不要進 list
                        ServerFrame.AuthOk,
                        is ServerFrame.LeaveOk,
                        is ServerFrame.Error,
                        is ServerFrame.Other -> {

                        }
                    }
                }
        }
        return flow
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
