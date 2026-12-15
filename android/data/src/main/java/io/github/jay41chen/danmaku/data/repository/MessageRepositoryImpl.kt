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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

// 「要抓歷史」的原因：Initial = 剛開始 collect；JoinOk = 收到 join_ok；Resync = 收到 resync（要先延遲再抓）
private enum class HistoryRequest { Initial, JoinOk, Resync }

// 抓歷史失敗時，第一次之後最多再重試幾次（總共最多 4 次 GET）；web client/src/realtime/connection.ts 的 HISTORY_MAX_ATTEMPTS = 3 是含第一次的總次數，這裡刻意多一次
private const val HISTORY_MAX_RETRIES = 3

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
    private val roomEventSource: RoomEventSource,
    private val config: RealtimeConfig,
) : MessageRepository {

    // 從 send() 到所有正在 collect roomMessages 的人的管道（單純 pub/sub）；只會 emit Sent 事件。
    // 沒有訂閱者時事件直接丟掉，所以 roomMessages 要先訂閱再抓歷史；
    // 這也要求 repository 是 singleton，send 與 roomMessages 才會共用同一條管道
    // extraBufferCapacity：沒有緩衝時 emit 要等每個 collector 都收下才返回，卡住的 collector 會讓 send() 一直停在「送出中」；
    // 有緩衝就在還有空位時立即返回。沒有 replay，所以沒有訂閱者時事件照樣丟掉
    private val localSends = MutableSharedFlow<MessageEvent>(extraBufferCapacity = 16)

    /**
     * 房間頁的訊息 list：collect 後先拿到歷史，之後自己每送出成功一則、或 WebSocket 收到事件，就再拿到一次更新後的完整 list。
     * WebSocket 事件：別人的新訊息會加進來、被封鎖的使用者的訊息會被移除、（重新）加入房間時會再抓一次歷史、依它重建 list（範圍內缺席的訊息會移除）；
     * resync 會在「最後一個 resync 之後」延遲（2.5 秒＋隨機 0–2 秒）再抓一次歷史重建 list（延遲內又來一個 resync 就重新計時）；其他事件忽略。
     * 抓歷史的時機只在 [HistoryRequest] 的處理迴圈決定：新的抓取請求會取消還在等延遲或還在 GET 的舊請求（舊的不會 emit 任何東西）。
     * 每個 collector 各自有一份 list（cold flow）；ViewModel 停止 collect（離開房間）時這份 list 就丟掉，不用手動清。
     *
     * @param publicId 房間的 public id；只收這間房的送出事件與 WebSocket 事件。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道。用來忽略「關於自己」的 user_hidden（見 [realtimeEvents]），也用來在重抓時保留自己的訊息。
     * @return Success(依 id 由小到大的完整 list，每次變動 emit 一次) / NotFound（房間不存在）/ Failure（抓歷史失敗）。
     * 實作用 channelFlow：每個 collector 各自一份 historyRequests 和處理迴圈（cold flow），而且可以在裡面 launch 子 coroutine 與主流程同時跑。
     *
     * @see MessageRepositoryImplTest roomMessages_* 的情境
     */
    override fun roomMessages(publicId: String, selfId: Long?): Flow<RoomMessagesResult> =
        channelFlow {
            // 「要抓歷史」的請求管道；用 Channel 不用 MutableSharedFlow(replay = 0)：
            // Initial 可能在下面的處理迴圈開始 collect 之前就送出，SharedFlow 會直接丟掉，Channel 會先存著（UNLIMITED 所以 send 不會卡住）
            val historyRequests = Channel<HistoryRequest>(Channel.UNLIMITED)

            // 唯一真的去抓歷史的地方：依序收請求，每個請求抓完把事件 send 給下游。
            // 用 collectLatest：新請求進來時，前一個還在 delay 或 GET 的請求會被取消、不會 emit（RxJava 的 switchMap）
            launch {
                historyRequests.receiveAsFlow().collectLatest { request ->
                    // resync 代表 server 的 PubSub 重建或 Redis 重連過，這段空窗的訊息不會補推，要自己抓歷史；
                    // 正式值 2.5 秒＋隨機 0–2 秒（RealtimeModule）：固定的部分讓陸續到的 resync 合併（每個新 resync 取消前一個、重新計時），
                    // 隨機的部分把同房觀眾的 GET 攤開；同 web client/src/realtime/connection.ts
                    if (request == HistoryRequest.Resync) delay(config.resyncDelayMillis().milliseconds)
                    // 這裡的 send 是 channelFlow 的（放進這個 Flow 的輸出），不是 repository 的 send()（那個是 POST 發彈幕）
                    send(historyEvent(publicId))
                }
            }

            // 自己送出成功的事件（整個 app 共用一條 localSends）
            launch {
                localSends
                    // 訂閱 localSends 生效之後才送出 Initial 請求，用 onSubscription 不用 onStart：
                    // onStart 時 Initial 在訂閱生效前就進了 channel，處理迴圈若在別的 thread 可能搶在訂閱前開始 GET，
                    // 這個空檔內 POST 完成的 send() 既不在歷史裡、也沒被 localSends 收到，訊息就漏了（Q842）；onSubscription 保證請求出現時訂閱已生效
                    .onSubscription { historyRequests.send(HistoryRequest.Initial) }
                    // localSends 是整個 app 共用的，別間房的 Sent 也會流過來（例如在別間房送出、POST 還沒回來就換到這間房），只留這間房的
                    .filter { event -> event is MessageEvent.Sent && event.publicId == publicId }
                    .collect { send(it) }
            }

            // WebSocket 事件；這裡 collect 到 collector 取消為止，取消時上面兩個 launch 也一起取消
            realtimeEvents(publicId, selfId, historyRequests).collect { send(it) }
        }
            // 每個事件依 applyMessageEvent 算出新的狀態；Initial 的 result 是 null = 歷史還沒回來、沒有東西可顯示（不能先 emit 空的 Success）
            .scan(MessageUpdate(RoomMessagesState.Initial, emptyList())) { update, event ->
                applyMessageEvent(update.state, event, selfId)
            }
            // 丟掉還沒有 list 的狀態（scan 先發出的初始值、以及 list 出現前收到訊息的狀態）；mapNotNull 取出非 null 的 result；
            // effects 只掛在這一次 emission 的 Success 上（不在累加的 state 裡）；list 出現前產生的 effects 直接丟掉（那時還沒有東西在飛）
            .mapNotNull { update ->
                when (val result = update.state.result) {
                    is RoomMessagesResult.Success -> result.copy(effects = update.effects)
                    else -> result
                }
            }

    /**
     * 把這間房的 WebSocket frame 轉成 [MessageEvent]：房間畫面的 list 要套用的就轉成事件，不需要的就不發出；
     * 需要抓歷史的 frame（JoinOk / Resync）不自己抓，只往 [historyRequests] 丟請求。
     * 由 [roomMessages] 呼叫。collect 期間會一直訂閱 [roomEventSource]（連線因此保持開著）。
     *
     * @param publicId 房間的 public id；傳給 [roomEventSource] 訂閱這間房。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道（此時沒有任何 user_hidden 會被當成關於自己）。
     * @param historyRequests 「要抓歷史」請求的出口；JoinOk 丟 JoinOk、Resync 丟 Resync，由 [roomMessages] 的處理迴圈決定怎麼抓。
     * @return 要套用到 list 的事件；沒有對應事件的 frame 不發出任何東西。
     */
    private fun realtimeEvents(
        publicId: String,
        selfId: Long?,
        historyRequests: SendChannel<HistoryRequest>,
    ): Flow<MessageEvent> =
        // transform 的 lambda 裡可以 emit 0 個或多個事件；不需要 channelFlow：這裡不再 launch 子 coroutine，丟請求（UNLIMITED channel）也不會卡住後面的 frame
        roomEventSource.roomEvents(publicId).transform { serverFrame ->
            when (serverFrame) {
                // open 到 join_ok（server 完成訂閱）之間的訊息可能漏掉，所以 join_ok 後補抓；
                // 會取消還在等的 resync（馬上抓、之後不再多抓一次）
                is ServerFrame.JoinOk -> historyRequests.send(HistoryRequest.JoinOk)

                is ServerFrame.Resync -> historyRequests.send(HistoryRequest.Resync)

                is ServerFrame.NewMessage -> emit(MessageEvent.Received(serverFrame.message))

                is ServerFrame.UserHidden -> {
                    // shadow-ban 時 server 不把 user_hidden 發給本人，但認人靠連線的 auth；
                    // auth 被拒降成訪客的連線認不出是誰，本人也會收到，照做的話自己的彈幕會消失、看出被 ban，所以 client 再擋一次
                    if (serverFrame.userId != selfId) {
                        emit(MessageEvent.UserHidden(serverFrame.userId))
                    }
                }

                // 這些 frame 跟訊息 list 無關；when 不寫 else：server 新增 frame 種類時這裡會編譯失敗，逼人決定新 frame 要不要進 list
                ServerFrame.AuthOk,
                is ServerFrame.LeaveOk,
                is ServerFrame.Error,
                is ServerFrame.Other -> {
                }
            }
        }

    /**
     * 抓歷史並包成事件；暫時性的失敗會自動重試，只有最後一次的結果會變成事件（中間失敗的不會往外傳）。
     * 重試寫在這裡而不是 OkHttp interceptor：interceptor 會套在每個 request 上（send 的 POST 不能重送）、
     * 只能用 Thread.sleep 擋住（collectLatest 取消不了）、也沒辦法用 virtual time 測。
     *
     * @param publicId 房間的 public id。
     * @return 最後一次 [history] 成功 → HistoryLoaded；NotFound 或（重試用完／不重試的）Failure → HistoryFailed。
     */
    private suspend fun historyEvent(publicId: String): MessageEvent {
        var result = history(publicId)
        // retry 是 0、1、2，就是 config.backoff 要的「第幾次（從 0 起算）」；迴圈跑完代表重試用完，最後一次 GET 後不再等，失敗直接往外傳
        for (retry in 0 until HISTORY_MAX_RETRIES) {
            // 成功／NotFound／不會好轉的失敗直接離開；中間的失敗不往外傳，只有最後的 result 會在下面轉成事件
            if (!isRetryable(result)) break
            // 等待用 delay 所以可取消：roomMessages 的 collectLatest 來了新的歷史請求時，會取消正在等的重試
            delay(config.backoff(retry).milliseconds)
            result = history(publicId)
        }

        return when (result) {
            is RoomMessagesResult.Failure,
            RoomMessagesResult.NotFound -> MessageEvent.HistoryFailed(result)

            is RoomMessagesResult.Success -> MessageEvent.HistoryLoaded(result.messages)
        }
    }

    /**
     * 這次 [history] 的結果值不值得再打一次。
     * 只有 NetworkError / Unavailable（503）是暫時性的；4xx 重試也不會變：401 已由 UnauthorizedRetryInterceptor 刷新並重試過一次，
     * RateLimited 是 server 要我們等得比這個 backoff 更久，room_not_found 在 [history] 已轉成 NotFound（不是 Failure）。
     */
    private fun isRetryable(result: RoomMessagesResult): Boolean =
        result is RoomMessagesResult.Failure &&
            (result.error is ApiError.NetworkError || result.error is ApiError.Unavailable)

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
                // 讓正在看這間房的 roomMessages 加上這則；用 emit 不用 tryEmit：buffer 滿時 tryEmit 會回 false、事件丟掉；emit 會等到有空位（Q843 追加題）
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
