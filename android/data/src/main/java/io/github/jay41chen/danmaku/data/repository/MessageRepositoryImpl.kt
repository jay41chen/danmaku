package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.di.IdempotencyKeyGenerator
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.remote.realtime.ServerFrame
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.model.SendError
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

// 「要抓歷史」的原因：Initial = 剛開始 collect；JoinOk = 收到 join_ok；Resync = 收到 resync（要先延遲再抓）
private enum class HistoryRequest { Initial, JoinOk, Resync }

// handleRoomMessagesCommands 的輸入：畫面下的指令，或 reducer 要求抓的舊頁
private sealed interface CommandHandlerInput {
    data class FromScreen(val command: RoomMessagesCommand) : CommandHandlerInput
    data class OlderPageToFetch(val beforeId: Long) : CommandHandlerInput
}

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
    private val roomEventSource: RoomEventSource,
    private val config: RealtimeConfig,
    private val pendingStore: PendingSendLocalDataSource,
    private val keyGenerator: IdempotencyKeyGenerator,
    // 送出（POST）在這個 scope 跑，不在呼叫端的 coroutine：離開房間、ViewModel 被清掉都不會取消正在送的 POST
    @ApplicationScope private val applicationScope: CoroutineScope,
) : MessageRepository {

    // 從 deliver() 到所有正在 collect roomMessages 的人的管道（單純 pub/sub）；只會 emit Sent 事件。
    // 沒有訂閱者時事件直接丟掉，所以 roomMessages 要先訂閱再抓歷史；
    // 這也要求 repository 是 singleton，deliver 與 roomMessages 才會共用同一條管道
    // extraBufferCapacity：沒有緩衝時 emit 要等每個 collector 都收下才返回，卡住的 collector 會讓 deliver() 停住、待送紀錄一直停在「送出中」（Sending）；
    // 有緩衝就在還有空位時立即返回。沒有 replay，所以沒有訂閱者時事件照樣丟掉
    private val sentEvents = MutableSharedFlow<MessageEvent>(extraBufferCapacity = 16)

    /**
     * 房間頁的訊息 list：collect 後先拿到歷史，之後自己每送出成功一則、或 WebSocket 收到事件，就再拿到一次更新後的完整 list。
     * WebSocket 事件：別人的新訊息會加進來、被封鎖的使用者的訊息會被移除、（重新）加入房間時會再抓一次歷史、依它重建 list（範圍內缺席的訊息會移除）；
     * resync 會在「最後一個 resync 之後」延遲（2.5 秒＋隨機 0–2 秒）再抓一次歷史重建 list（延遲內又來一個 resync 就重新計時）；其他事件忽略。
     * 抓歷史的時機只在 [HistoryRequest] 的處理迴圈決定：新的抓取請求會取消還在等延遲或還在 GET 的舊請求（舊的不會 emit 任何東西）。
     * 每個 collector 各自有一份 list（cold flow）；ViewModel 停止 collect（離開房間）時這份 list 就丟掉，不用手動清。
     *
     * @param publicId 房間的 public id；只收這間房的送出事件與 WebSocket 事件。
     * @param selfId 目前使用者的 user id；null = 訪客或還不知道。用來忽略「關於自己」的 user_hidden（見 [realtimeEvents]），也用來在重抓時保留自己的訊息。
     * @param commands 畫面下的指令（[RoomMessagesCommand]）；和歷史的抓取請求各走各的，互不取消。
     * @return Loaded(依 id 由小到大的完整 list，每次變動 emit 一次) / NotFound（房間不存在）/ Failed（抓歷史失敗）。
     * 實作用 channelFlow：每個 collector 各自一份 historyRequests 和處理迴圈（cold flow），而且可以在裡面 launch 子 coroutine 與主流程同時跑。
     *
     * @see MessageRepositoryImplTest roomMessages_* 的情境
     */
    override fun roomMessages(
        publicId: String,
        selfId: Long?,
        commands: Flow<RoomMessagesCommand>,
    ): Flow<RoomMessagesState> = flow {
        // reducer 要求抓的舊頁（值是 beforeId）；在 flow 裡建立，所以每個 collector 各一條
        val fetchBeforeIds = Channel<Long>(Channel.UNLIMITED)

        val messageStates = channelFlow {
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

            // 畫面的指令（抓更舊一頁、回到最新一則）；不經 historyRequests：那邊的 collectLatest 會讓重抓歷史和抓舊頁互相取消
            launch {
                handleRoomMessagesCommands(
                    publicId,
                    commands,
                    fetchBeforeIds = fetchBeforeIds.receiveAsFlow(),
                    messageEvents = this@channelFlow,
                )
            }

            // 自己送出成功的事件（整個 app 共用一條 sentEvents）
            launch {
                sentEvents
                    // 訂閱 sentEvents 生效之後才送出 Initial 請求，用 onSubscription 不用 onStart：
                    // onStart 時 Initial 在訂閱生效前就進了 channel，處理迴圈若在別的 thread 可能搶在訂閱前開始 GET，
                    // 這個空檔內 POST 完成的 deliver() 既不在歷史裡、也沒被 sentEvents 收到，訊息就漏了（Q842）；onSubscription 保證請求出現時訂閱已生效
                    .onSubscription { historyRequests.send(HistoryRequest.Initial) }
                    // sentEvents 是整個 app 共用的，別間房的 Sent 也會流過來（例如在別間房送出、POST 還沒回來就換到這間房），只留這間房的
                    .filter { event -> event is MessageEvent.Sent && event.publicId == publicId }
                    .collect { send(it) }
            }

            // WebSocket 事件；這裡 collect 到 collector 取消為止，取消時上面三個 launch 也一起取消
            realtimeEvents(publicId, selfId, historyRequests).collect { send(it) }
        }
            // 每個事件依 applyMessageEvent 算出新的狀態；Initial 的 result 是 null = 歷史還沒回來、沒有東西可顯示（不能先 emit 空的 Loaded）
            .scan(MessageUpdate(MessageListState.Initial, emptyList())) { update, event ->
                applyMessageEvent(update.state, event, selfId)
            }
            // reducer 決定要抓時，交回給 handleRoomMessagesCommands 去抓
            .onEach { update -> update.fetchBeforeId?.let { fetchBeforeIds.trySend(it) } }
            // 丟掉還沒有 list 的狀態（scan 先發出的初始值、以及 list 出現前收到訊息的狀態）；mapNotNull 取出非 null 的 result；
            // effects 只掛在這一次 emission 的 Loaded 上（不在累加的 state 裡）；list 出現前產生的 effects 直接丟掉（那時還沒有東西在飛）
            .mapNotNull { update ->
                when (val result = update.state.result) {
                    is RoomMessagesState.Loaded -> result.copy(effects = update.effects)
                    else -> result
                }
            }

        emitAll(messageStates)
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
     * 收畫面的指令和 reducer 要求抓的舊頁：指令變成事件送出；要抓的頁發 request，結果變成事件送出。
     *
     * @param publicId 房間的 public id。
     * @param commands 畫面下的指令。
     * @param fetchBeforeIds reducer 要求抓的舊頁，值是 request 要帶的 beforeId。
     * @param messageEvents 事件的出口；送進去的事件會套用到這間房的訊息 list 上。
     */
    private suspend fun handleRoomMessagesCommands(
        publicId: String,
        commands: Flow<RoomMessagesCommand>,
        fetchBeforeIds: Flow<Long>,
        messageEvents: SendChannel<MessageEvent>,
    ): Unit = coroutineScope {
        // 區域變數：每個 collector（進一次房間）各有一份；放在 class 上的話，一間房的 request 會擋住另一間房。
        var loadOlderJob: Job? = null
        // 兩個來源併成一個 collect：loadOlderJob 只有這一個 coroutine 在讀寫
        val inputs = merge(
            commands.map { CommandHandlerInput.FromScreen(it) },
            fetchBeforeIds.map { CommandHandlerInput.OlderPageToFetch(it) },
        )
        inputs.collect { input ->
            when (input) {
                // 開子 coroutine，request 期間才能繼續收指令。
                is CommandHandlerInput.OlderPageToFetch -> {
                    // 舊的 request 可能還在跑（指令連著下時），它晚到的失敗會被當成這一次的
                    loadOlderJob?.cancel()
                    loadOlderJob = launch {
                        messageEvents.send(element = olderEvent(publicId = publicId, beforeId = input.beforeId))
                    }
                }

                is CommandHandlerInput.FromScreen -> when (input.command) {
                    // 要不要抓由 reducer 決定（上一頁還在抓就不抓）
                    RoomMessagesCommand.LoadOlder ->
                        messageEvents.send(element = MessageEvent.OlderRequested)

                    RoomMessagesCommand.ReturnToNewest -> {
                        // 取消是因為這個 request 不需要了；晚到的舊頁由 reducer 靠 awaitedBeforeId 擋掉。
                        loadOlderJob?.cancelAndJoin()
                        messageEvents.send(element = MessageEvent.ReturnedToNewest)
                    }
                }
            }
        }
    }


    /**
     * 抓更舊的一頁並包成事件；暫時性的失敗會自動重試（同 [historyWithRetry]）。
     *
     * @param publicId 房間的 public id。
     * @param beforeId 只抓 id 比它小的訊息。
     * @return 成功 → OlderLoaded；其他（含房間不存在）→ OlderLoadFailed；兩者都帶著 [beforeId]。
     */
    private suspend fun olderEvent(publicId: String, beforeId: Long): MessageEvent =
        when (val result = historyWithRetry(publicId, beforeId)) {
            is RoomMessagesState.Loaded ->
                MessageEvent.OlderLoaded(beforeId, result.messages, hasOlder = result.canLoadOlder)

            is RoomMessagesState.Failed,
            RoomMessagesState.NotFound -> MessageEvent.OlderLoadFailed(beforeId)
        }

    /**
     * 抓最新一頁歷史並包成事件。
     *
     * @param publicId 房間的 public id。
     * @return 成功 → HistoryLoaded；NotFound 或 Failed → HistoryFailed。
     */
    private suspend fun historyEvent(publicId: String): MessageEvent =
        when (val result = historyWithRetry(publicId, beforeId = null)) {
            is RoomMessagesState.Failed,
            RoomMessagesState.NotFound -> MessageEvent.HistoryFailed(result)

            is RoomMessagesState.Loaded ->
                MessageEvent.HistoryLoaded(result.messages, hasOlder = result.canLoadOlder)
        }

    /**
     * 抓一頁歷史；暫時性的失敗（含 429）會自動重試，只回傳最後一次的結果（中間失敗的不會往外傳）。
     * 重試寫在這裡而不是 OkHttp interceptor：interceptor 會套在每個 request 上（send 的 POST 不能重送）、
     * 只能用 Thread.sleep 擋住（coroutine 取消不了）、也沒辦法用 virtual time 測。
     *
     * @param publicId 房間的 public id。
     * @param beforeId 傳給 [history]。
     * @return 最後一次 [history] 的結果。
     */
    private suspend fun historyWithRetry(publicId: String, beforeId: Long?): RoomMessagesState {
        var result = history(publicId, beforeId)
        // retry 是 0、1、2，就是 config.backoff 要的「第幾次（從 0 起算）」；迴圈跑完代表重試用完，最後一次 GET 後不再等，失敗直接往外傳
        // 上限 GET_MAX_RETRIES 是含第一次共 4 次；web client/src/realtime/connection.ts 的 HISTORY_MAX_ATTEMPTS = 3 是含第一次的總次數，這裡刻意多一次
        for (retry in 0 until GET_MAX_RETRIES) {
            // 成功／NotFound／不會好轉的失敗直接離開
            val waitMillis = historyRetryDelayMillis(result, retry) ?: break
            // 等待用 delay 所以可取消：呼叫端的 coroutine 被取消（例如新的歷史請求取代舊的）時，正在等的重試也停
            delay(waitMillis.milliseconds)
            result = history(publicId, beforeId)
        }
        return result
    }

    /**
     * 這次 [history] 失敗後，隔多久再打一次。
     * 只有 NetworkError / Unavailable（503）/ RateLimited（429）是暫時性的；其他 4xx 重試也不會變：
     * 401 已由 UnauthorizedRetryInterceptor 刷新並重試過一次，room_not_found 在 [history] 已轉成 NotFound（不是 Failed）。
     *
     * @param result 這次 [history] 的結果。
     * @param retry 第幾次重試（從 0 起算）。
     * @return 要等的毫秒數；null = 不重試。
     */
    private fun historyRetryDelayMillis(result: RoomMessagesState, retry: Int): Long? {
        if (result !is RoomMessagesState.Failed) return null
        return when (val error = result.error) {
            // 429 不用 backoff，照 Retry-After 等（見 rateLimitWaitMillis）
            is ApiError.RateLimited -> rateLimitWaitMillis(error, config.rateLimitJitterMillis())
            ApiError.NetworkError, ApiError.Unavailable -> config.backoff(retry)
            else -> null
        }
    }

    // 歷史訊息（只給 roomMessages 與測試用，不是 domain 介面的一部分）：保留 server 的順序（新的在前）；404 room_not_found 轉成 NotFound，其他失敗原樣帶上去
    // beforeId 不是 null 時只抓比它舊的那一頁；回傳的 canLoadOlder = server 說有沒有比這一頁更舊的
    internal suspend fun history(publicId: String, beforeId: Long? = null): RoomMessagesState {
        return when (val result = remoteSource.history(publicId, beforeId)) {
            is ApiResult.Success -> {
                val page = result.value.body().orEmpty().map { it.toMessage() }
                // header 不是剛好 "true" / "false"（舊版 server 沒有）時，用「這一頁不是空的」代替
                val hasOlder = result.value.headers()["Has-More"]?.toBooleanStrictOrNull()
                    ?: page.isNotEmpty()
                RoomMessagesState.Loaded(page, canLoadOlder = hasOlder)
            }

            is ApiResult.Failure -> {
                val error = result.error
                if (error is ApiError.Other && error.code == "room_not_found") {
                    RoomMessagesState.NotFound
                } else {
                    RoomMessagesState.Failed(error)
                }
            }
        }
    }

    /**
     * 發送一則訊息：建立一筆 Sending 的待送紀錄，在 app 層級的 scope 開始送，然後馬上返回（不等 POST）。
     *
     * @param publicId 房間的 public id。
     * @param content 訊息內容，原樣送出（不 trim）。
     * @param ownerUserId 按送出的帳號的 user id；記在待送紀錄上，這筆之後的送出與重送都用這個帳號的 token。
     */
    override suspend fun send(publicId: String, content: String, ownerUserId: Long) {
        // key 在按下送出的當下產生、跟著這筆紀錄走：之後的重送都沿用它，server 才認得出是同一則
        val key = keyGenerator.newKey()
        val pending =
            PendingSend(
                key = key,
                content = content,
                publicId = publicId,
                ownerUserId = ownerUserId,
                status = PendingSendStatus.Sending,
            )
        pendingStore.add(pending)
        // 用 app 層級的 scope：離開房間（viewModelScope 取消）時 POST 照樣跑完，紀錄才不會永遠卡在 Sending（Q914）
        applicationScope.launch { deliver(key) }
    }

    /**
     * 重送一筆失敗的待送紀錄：沿用原本的 key，狀態改回 Sending 再送一次。
     *
     * @param key 待送紀錄的 key；找不到、或狀態不是 Failed 就什麼都不做（不發 request）。
     */
    override suspend fun resend(key: String) {
        // 只有 Failed 才重送：Sending 的再送一次會多一個同 key 的 POST，也破壞「一次只送一則」；
        // 檢查和改成 Sending 是同一個原子操作，連點兩下只有一個會拿到 true
        if (!pendingStore.markSendingIfFailed(key)) return
        // 同 send：用 app 層級的 scope（Q914）
        applicationScope.launch { deliver(key) }
    }

    /**
     * 實際送出一筆待送紀錄，並依結果更新紀錄。
     * 這是一般的 suspend function：會一直 suspend 到 POST 結束、紀錄更新完才返回；在哪個 scope 跑由呼叫端決定（[send] 與 [resend] 丟進 [applicationScope]）。
     *
     * @param key 要送的待送紀錄的 key；同時是這次 POST 的 Idempotency-Key。
     */
    private suspend fun deliver(key: String) {
        // 紀錄可能在排進來之前就被刪掉（使用者按了刪除），那就不送
        val pending = pendingStore.get(key) ?: return
        val result = remoteSource.send(
            publicId = pending.publicId,
            idempotencyKey = pending.key,
            body = SendMessageRequest(content = pending.content),
            // 明確指定帳號：重送時目前使用中的帳號可能已經換人，沒有這個 tag 會用現在帳號的 token 送出別人打的字
            accountTag = AccountTag(pending.ownerUserId),
        )
        when (result) {
            is ApiResult.Failure -> {
                // 失敗時紀錄留著，畫面顯示「重送／刪除」；重送沿用同一個 key
                pendingStore.updateStatus(
                    key,
                    PendingSendStatus.Failed(result.error.toSendError())
                )
            }

            is ApiResult.Success -> {
                // 先 emit 再移除：中間那一瞬間畫面最多重複一則，反過來會讓訊息短暫消失（Q913）；WS 先到時同 key 的 pending 列會被藏起來
                sentEvents.emit(
                    MessageEvent.Sent(
                        publicId = pending.publicId,
                        message = result.value.toMessage(),
                    )
                )
                pendingStore.remove(key)
            }
        }
    }

    override suspend fun discard(key: String) {
        pendingStore.remove(key)
    }

    override fun pendingSends(publicId: String, userId: Long?): Flow<List<PendingSend>> =
    // 只留這個帳號送的：換帳號後看不到前一個帳號失敗的列，也就按不到重送；訪客（null）一律空
        // （之後換 Room 可改成 DAO 的 WHERE publicId = ? AND ownerUserId = ?）
        pendingStore.observe(publicId).map { list -> list.filter { it.ownerUserId == userId } }

    // 共用錯誤轉成 send 的結果；特有的是 content_* 開頭與 room_not_found 的 code，以及 RateLimited
    private fun ApiError.toSendError(): SendError = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code?.startsWith("content_") == true) {
                SendError.InvalidContent(code)
            } else if (code == "room_not_found") {
                SendError.RoomNotFound
            } else {
                SendError.Other(this)
            }
        }

        is ApiError.RateLimited -> SendError.RateLimited(retryAfterSeconds)
        else -> SendError.Other(this)
    }
}
