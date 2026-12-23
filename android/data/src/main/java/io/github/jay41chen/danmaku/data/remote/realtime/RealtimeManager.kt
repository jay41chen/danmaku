package io.github.jay41chen.danmaku.data.remote.realtime

import android.util.Log
import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.di.BaseUrl
import io.github.jay41chen.danmaku.data.di.UnauthClient
import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "RealtimeManager"

// 全 app 共用的一條即時連線（ADR 0028）：有人 collect roomEvents 時開連線、都沒人時關
@Singleton
internal class RealtimeManager @Inject constructor(
    @param:UnauthClient private val okHttp: OkHttpClient,
    @BaseUrl baseUrl: String,
    private val accountSource: AccountLocalDataSource,
    private val tokenSessionManager: TokenSessionManager,
    private val json: Json,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val foregroundSource: AppForegroundSource,
    private val config: RealtimeConfig,
) : RoomEventSource {
    private val request = Request.Builder().url(baseUrl + "ws").build()

    // 只給 webSocketEvents 用的 client：加上 protocol-level ping（心跳）。
    // PING_INTERVAL_SECONDS 要跟 server/internal/handler/ws.go 的 wsPingPeriod 一致。
    // ping 是 WebSocket 的 control frame：gorilla 預設的 ping handler 會自動回 pong（gorilla/websocket v1.5.3 conn.go:1158-1170），
    // 而且 control frame 不算進 server 每條連線每秒 5 個 frame 的限流（限流在 onMessage 才套用，見 server/internal/ws/client.go 的 ReadLoop）；
    // 下一次 ping 時還沒收到上一次的 pong，OkHttp 就會讓 socket 失敗（onFailure），之後走 backoff 重連
    private val wsClient: OkHttpClient = okHttp.newBuilder()
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .build()

    // 目前每個 roomEvents collector 各佔一筆（依訂閱順序）；想要的房間是最後一筆，空 list = 不在任何房
    private val roomSubscribers = MutableStateFlow<List<String>>(emptyList())

    // 最後一個 roomEvents collector 離開後，連線再留 roomSwitchGraceMillis（正式 5 秒）才關（WhileSubscribed 的 stopTimeout）。
    // 為什麼：離開房間後很快進另一間，可以在同一條 socket 上 leave / join，不用重開 socket（TLS + upgrade + auth，見 ADR 0028）；代價是離開房間後 socket 最多多開這段時間、不在任何房間。
    // 寬限內重新訂閱同一間房（例如 reload()）：被合併的只有 WhileSubscribed 的訂閱數，所以 socket 不重開；
    // roomSubscribers 的 [A]→[]→[A] 不一定會被合併：keepInSync 看到 [] 就送 Leave 再 Join A，server 回新的 JoinOk（JoinOk 重抓補洞）；
    // 被合併就沒有新的 JoinOk，由新 collector 訂閱 frame 後自己的 Initial 歷史 GET 補洞。兩種情況都不會漏訊息。
    // 跟 backgroundGraceMillis 不同：進背景時房間頁仍在 collect（Lazily），訂閱數不會掉到 0，關連線的是 foregroundGatedFrames() 的背景寬限。
    //
    // replay = 0：晚來的人不會收到舊的 frame
    // 前景 / 背景的切換在 foregroundGatedFrames() 裡處理，roomSubscribers 不受影響（所以回前景時新連線會重送 join）
    private val roomFrames: SharedFlow<RoomFrame> =
        foregroundGatedFrames().shareIn(
            scope,
            SharingStarted.WhileSubscribed(config.roomSwitchGraceMillis),
            replay = 0,
        )

    /**
     * 收某一間房的即時事件。房間畫面的資料層（B2c）會 collect 它。
     *
     * collect 期間連線是開著的，而且會向 server 請求（send join）這間房；同時有多個人 collect 時，以最後開始 collect 的那間房為準（last subscriber wins）。
     *
     * @param publicId 房間的 public id。
     * @return 這間房的 [ServerFrame]（JoinOk、NewMessage、UserHidden、Resync）；collect 結束時自動離開房間。
     */
    override fun roomEvents(publicId: String): Flow<ServerFrame> {
        // 用 onSubscription 不用 onStart：訂閱生效後才加進 list；onStart 在訂閱前就執行，那時讓連線啟動的訂閱還沒就位
        return roomFrames.onSubscription {
            roomSubscribers.update { it + publicId }
        }
            // it - publicId 只移除一筆：同房間的另一個 collector 還留著自己那筆
            // 用 update：兩個 collector 可能同時在不同 thread 結束，讀 list、改、寫回要是原子的
            // 最後一筆被移掉時，前一個訂閱者的房間會變回想要的房間
            .onCompletion { roomSubscribers.update { it - publicId } }
            // message frame 本身沒帶房間，靠 join_ok / leave_ok 標記的 room 分辨是不是這間房的
            .filter { it.room == publicId }
            .map { it.frame }
    }

    // 不是 CancellationException：要讓它被 retryWhen 接住，而不是被當成 collector 取消
    private class ReconnectAsGuest : Exception()

    // server 正常關閉連線（close frame）時丟：webSocketEvents 對這種情況是正常結束，要變成例外 connection() 的 retryWhen 才會重連
    // 不是 CancellationException：不然會被當成 collector 取消
    // code 是 server 的 close code；null = 沒收到 SocketEvent.Closed
    private class ServerClosed(val code: Int?) : Exception("server closed the connection, code=$code")

    /**
     * 只在前景時開著連線；進背景超過寬限時間才關，回前景再開新的。
     *
     * @return 前景時等於 [connection] 的 frame；背景（超過寬限時間）時沒有 frame、連線已關閉。
     */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private fun foregroundGatedFrames(): Flow<RoomFrame> {
        val flow = foregroundSource.isForeground
            // 只有「切到背景」要延遲：短暫離開 app（例如看通知）不會斷線；回前景（true → 0）立刻生效
            .debounce { inForeground ->
                if (inForeground) {
                    0L
                } else {
                    config.backgroundGraceMillis
                }
            }
            // 要放在 debounce 之後：前景 → 背景（短於寬限時間，被 debounce 丟掉）→ 前景 會變成連續兩個 true，
            // 不擋掉的話 flatMapLatest 會取消再重開 socket；放在 debounce 前面沒用，因為那裡的值有變（true, false, true）
            .distinctUntilChanged()
            // 新值進來時 flatMapLatest 會先取消前一個內部 flow：false 取消 connection()，socket 就關了（取消會傳到 WebSocketEvents.kt 的 awaitClose）；
            // 所以寬限時間一定要在 flatMapLatest 之前套用（放在 false 分支裡 delay，socket 早就關了）
            // 背景時 roomSubscribers 不動；回前景的新 socket 從空的 SocketState 開始，reconcile 會重送 auth / join，
            // server 回的 JoinOk 會讓房間訊息 pipeline 重抓歷史（ADR 0030），背景漏掉的訊息就是這樣補回來的；
            // ViewModel 用 SharingStarted.Lazily，所以背景期間畫面上的清單還在
            .flatMapLatest { inForeground ->
                if (inForeground) {
                    connection()
                } else {
                    // 背景：沒有 socket、也不重連（省電、省流量）
                    emptyFlow()
                }
            }
        return flow
    }

    // 連線中斷後的重連策略（B3a）；一條連線的生命週期在 oneSocket()
    private fun connection(): Flow<RoomFrame> {
        // 每次呼叫 connection() 各自一份：flatMapLatest 每次回前景都會重新呼叫，所以計數從 0 開始
        // 注意：不要把回傳的 Flow 存起來 collect 兩次，兩次 collect 會共用這個計數
        // 不用 retryWhen 自己的 attempt 參數：它不會歸零，而且 ReconnectAsGuest 也會被算進去
        var failTimes = 0
        val flow = oneSocket()
            // onEach 和 retryWhen 在同一個 collector coroutine 裡依序執行，所以普通的 var 就夠，不用 atomic
            .onEach {
                when (it.frame) {
                    // 收到 JoinOk 才歸零，不是 socket 一開就歸零：server 先 upgrade WebSocket 才檢查連線數上限，
                    // 開起來的 socket 仍可能被拒絕；只有 JoinOk 能證明連線真的可用（跟 web client 同規則，client/src/realtime/connection.ts 約第 338 行）
                    is ServerFrame.JoinOk -> failTimes = 0
                    else -> {}
                }
            }
            .retryWhen { cause, _ ->
                // collector 已經被取消就在這裡停下，不要再多開一條 socket：
                // ReconnectAsGuest 分支沒有 suspension point（沒有 delay），登出重連跟取消同時發生時會直接重新訂閱 oneSocket()；
                // 另一個分支的 delay 本來就會檢查取消
                currentCoroutineContext().ensureActive()
                when (cause) {
                    // 登出是正常操作不是失敗：立刻重連、不 backoff、計數不變
                    is ReconnectAsGuest -> {}
                    else -> {
                        // 連線失敗（OkHttp 的 IOException，含非 101 的 upgrade ProtocolException）是常態，不 log，免得刷屏；
                        // server 關閉記一行 INFO：每次 backoff 等待最多一行，而且只有 close code 能分辨 server 滿了（1013）和其他關閉；
                        // 其他例外多半是程式 bug，不 log 的話會被無限重試而完全看不到
                        if (cause is ServerClosed) {
                            Log.i(TAG, "realtime connection closed by server, code=${cause.code}")
                        } else if (cause !is IOException) {
                            Log.e(TAG, "realtime connection failed unexpectedly", cause)
                        }
                        // 先 delay 再加：第一次失敗等 backoff(0)
                        delay(config.backoff(failTimes))
                        failTimes += 1
                    }
                }
                // 永遠 true：前景時絕不放棄；進背景時由 flatMapLatest 取消這條 flow 來停止重試
                return@retryWhen true
            }
        return flow
    }

    // 使用者「想要」的狀態：token 或房間任一改變就更新
    private fun desiredState(): Flow<DesiredState> =
        combine(
            accountSource.current.map { it?.token?.accessToken },
            roomSubscribers.map { it.lastOrNull() },
        ) { token, room -> DesiredState(token, room) }

    /**
     * 讓這條連線持續追上 [desiredState]：補送 auth / join / leave；join 在期限內沒被 server 回答就退避、回退重送。
     * 永遠不會自己結束；要結束只能被取消，或丟 [ReconnectAsGuest]。
     *
     * @param socket 這條連線，frame 從這裡送出。
     * @param socketState 這條連線「已經送出去」的狀態；只有這個函式寫它，frame handler 會讀。
     * @param confirmedRoom server 目前確認這條連線在哪間房（JoinOk / LeaveOk 之後會變）；送出 join 後觀察它，等到 server 回答或逾時。
     * @param rejectedRoom server 回 ws_room_not_found 的那間房；null = 沒有被拒絕過；同樣送出 join 後觀察它，等到 server 回答或逾時。
     */
    private suspend fun keepInSync(
        socket: WebSocket,
        socketState: MutableStateFlow<SocketState>,
        confirmedRoom: StateFlow<String?>,
        rejectedRoom: StateFlow<String?>,
    ) {
        desiredState()
            .distinctUntilChanged()
            .collectLatest { desired ->
                var joinFailTimes = 0
                // 離開只有兩種：return（對上了／沒要進房）或 desired 變了被 collectLatest 取消
                while (true) {
                    // 補送「想要的」跟「已送出的」之間缺的 frame（auth / leave / join），回傳送完之後的狀態
                    // 「已送出的」每圈從 socketState.value 讀最新的
                    // 上一圈失敗時把 requestedRoom 退回過，這圈要照退回後的狀態補送
                    val afterSend = sendMissingFrames(
                        socket = socket,
                        desired = desired,
                        sent = socketState.value,
                    )
                    socketState.value = afterSend
                    // 不用驗收：沒有要進任何房間（auth / leave 送出就算完成，不重試）
                    if (afterSend.requestedRoom == null) {
                        return@collectLatest
                    }
                    // 等到 server 回答（JoinOk 或 ws_room_not_found），最多等 joinTimeoutMillis；逾時回 null
                    // 用 combine + first 觀察兩個 StateFlow，不是等完再讀一次 .value：JoinOk 一到就離開，開始等之前就到了也會馬上拿到
                    val answered = withTimeoutOrNull(config.joinTimeoutMillis.milliseconds) {
                        combine(confirmedRoom, rejectedRoom) { confirmed, rejected ->
                            joinSettled(afterSend, confirmed, rejected)
                        }.first { it }
                    }
                    // 驗收通過：server 確認進房，或明確說房間不存在（不必再試）
                    if (answered != null) {
                        return@collectLatest
                    }
                    // 沒對上：退避一下再重送，避免一直打 server
                    delay(config.backoff(joinFailTimes).milliseconds)
                    joinFailTimes += 1
                    //「已請求的房間」改回 server 確認的那間 → 下一圈 sendMissingFrames 會重送（需要時先 Leave 再 Join）
                    // 改回 confirmedRoom 不是 null：server 漏掉 Leave 時，requestedRoom 要留著舊房間，reconcile 才會補送 Leave
                    socketState.value = afterSend.copy(requestedRoom = confirmedRoom.value)
                }
            }
    }

    /**
     * 把「想要的」跟「已經送出去的」之間還沒送的 frame（auth / leave / join）補送出去。
     * reconcile 維持獨立的純函式，規則才能單獨做單元測試（ReconcileTest）；呼叫端用這個函式。
     *
     * @param socket 這條連線，frame 從這裡送出。
     * @param desired 使用者現在想要的 token 和房間。
     * @param sent 這條連線已經送出去的 token 和房間。
     * @return 送完之後「已經送出去的」狀態。
     */
    private fun sendMissingFrames(
        socket: WebSocket,
        desired: DesiredState,
        sent: SocketState
    ): SocketState =
        when (val plan = reconcile(desired, sent)) {
            // 變回訪客沒有 logout frame，要換一條新連線才行：
            // 丟出去會取消父 channelFlow → webSocketEvents → awaitClose 關掉 socket；connection() 的 retryWhen 立刻重連
            ReconcilePlan.Reconnect -> throw ReconnectAsGuest()

            is ReconcilePlan.Send -> {
                plan.frames.forEach { socket.send(it.encode(json)) }
                plan.next
            }
        }

    // 一條連線的完整生命週期；每次 collect 開一條新連線，連線結束 flow 就結束
    private fun oneSocket(): Flow<RoomFrame> = channelFlow {
        // 同步的 coroutine 和收 frame 的 handler 都會碰它，用 StateFlow 確保跨 thread 看得到最新值；新連線從空狀態開始
        val socketState = MutableStateFlow(SocketState(sentToken = null, requestedRoom = null))
        // server 目前確認這條連線在哪間房：由 frame handler 寫（nextConfirmedRoom），keepInSync 讀
        val confirmedRoom = MutableStateFlow<String?>(null)
        // server 回 ws_room_not_found 的那間房：由 frame handler 寫，keepInSync 讀（不用再等、也不重送）
        val rejectedRoom = MutableStateFlow<String?>(null)
        // 同步 coroutine 永遠不會自己結束；要留著 Job，socket 結束時才能取消它
        var syncJob: Job? = null
        // 這條連線自上次 AuthOk 之後是否已經 refresh 過：
        // 要用 AtomicBoolean，因為有兩個 coroutine 會寫它：frame handler（設 true / AuthOk 時設 false），以及 app scope 裡的 refresh coroutine（refresh 失敗時還回額度）
        val refreshedSinceAuthOk = AtomicBoolean(false)
        // server 關閉時帶的 close code；collect 結束後放進 ServerClosed
        var closeCode: Int? = null

        // 這個 collect 被取消時，callbackFlow 停在 awaitClose 的地方被取消 → 執行 awaitClose 的 lambda → socket.close(1000)（見 WebSocketEvents.kt）
        wsClient.webSocketEvents(request).collect { event ->
            when (event) {
                // 同步 coroutine 的失敗會一路傳回來：
                // keepInSync 丟 ReconnectAsGuest（變回訪客沒有 logout frame）→ 子 coroutine 失敗 → 父 channelFlow 被取消 → 連帶取消兄弟：正在 collect 的 webSocketEvents（見上方 collect）；
                // 之後 connection() 的 retryWhen 看到 ReconnectAsGuest，關掉這條、立刻重開一條
                // 新連線的 SocketState 是空的，所以會重送 auth / join
                is SocketEvent.Opened -> syncJob = launch {
                    keepInSync(event.socket, socketState, confirmedRoom, rejectedRoom)
                }

                is SocketEvent.Closed -> closeCode = event.code

                is SocketEvent.TextReceived -> {
                    // 解不出來的 frame 直接略過（絕不能把 token 印出來）
                    val frame = decodeServerFrame(json, event.text) ?: return@collect

                    if (frame is ServerFrame.Error && frame.code in AUTH_ERROR_CODES) {
                        // token 被 server 拒絕：換新的。新 token 會從 accountSource.current 流回來，reconcile 就會送 auth；
                        // refresh 失敗時連線維持訪客（backoff 重試是 B3）；refresh token 也失效時該帳號被移除、token 被清掉 → Reconnect；
                        // 本機還有其他帳號時，目前帳號會換成下一個，reconcile 就在同一條 socket 上用它的 token 送 auth（不一定變回訪客）
                        // 在這個當下讀 sentToken（不是在 launch 裡讀）：launch 執行時 socketState 可能已經變了
                        val sentToken = socketState.value.sentToken
                        // 用 app scope 而不是 channelFlow 的 scope：socket 隨時可能被取消（最後一個 collector 離開、重連、失敗）；
                        // refresh 做到一半被取消，若 server 已輪替 refresh token 但還沒存到本機，下次會拿舊的去 refresh，被 server 當成盜用而撤銷全部 session
                        // 每條連線在收到 AuthOk 之前最多 refresh 一次：server 一直拒絕、/refresh 卻一直成功時，
                        // 不擋的話會變成 auth ↔ refresh 無限迴圈，而且每圈都輪替 refresh token；
                        // 已 refresh 過就不再 refresh，這條連線維持訪客，直到重連，或新 token 的 auth 被 server 接受（收到 AuthOk 才重設）
                        if (sentToken != null && refreshedSinceAuthOk.compareAndSet(false, true)) {
                            scope.launch {
                                // refresh 失敗（回 null，例如沒網路）要把額度還回去，否則一次暫時性失敗就用掉這條連線唯一的機會；
                                // 還額度不會重啟迴圈：失敗時 token 沒變，reconcile 只在 desired.token != sentToken 時才送 auth，所以不會有新的 auth，也就不會再收到新的拒絕
                                // 用目前帳號，不用「送出去的 token 屬於誰」：socket 的身分本來就跟著目前帳號（level-triggered）。
                                // 被拒的 token 不是目前帳號的（中間切了帳號、或 HTTP 已經換過）時，refresh 比對 token 不同會直接回本機存的、不打 API，
                                // reconcile 再用目前帳號的 token 送 auth；沒有目前帳號（已登出）就不 refresh
                                val current = accountSource.current()
                                if (current != null &&
                                    tokenSessionManager.refresh(current.user.id, sentToken) == null
                                ) {
                                    refreshedSinceAuthOk.set(false)
                                }
                            }
                        }
                    }

                    // server 接受 auth 了：之後再被拒絕才又允許 refresh 一次
                    if (frame is ServerFrame.AuthOk) refreshedSinceAuthOk.set(false)

                    // 先套用 frame 再標記房間：JoinOk(B) 要標成 B，B2c 靠它知道該重抓歷史
                    confirmedRoom.value = nextConfirmedRoom(confirmedRoom.value, frame)

                    if (frame is ServerFrame.Error && frame.code == "ws_room_not_found") {
                        // 房間不存在，重送 join 沒有意義；房間畫面的 NotFound 由歷史訊息的 GET 負責
                        rejectedRoom.value = socketState.value.requestedRoom
                    }

                    // 只有跟房間有關的 frame 往下游送；其他（AuthOk、LeaveOk、Error、Other）在這裡處理完或略過
                    when (frame) {
                        is ServerFrame.NewMessage,
                        is ServerFrame.UserHidden,
                        is ServerFrame.Resync,
                        is ServerFrame.JoinOk -> send(RoomFrame(confirmedRoom.value, frame))

                        else -> Unit
                    }
                }
            }
        }
        // webSocketEvents 正常結束（server 正常關閉）：channelFlow 要等所有子 coroutine 結束才會完成，
        // 同步 coroutine 不會自己結束，不取消的話 oneSocket 會卡住、上游永遠不結束
        syncJob?.cancel()
        // 讓 connection() 的 retryWhen 看到「這條連線結束了」，而不是上游正常完成
        // 通常 collector 取消時不會跑到這裡：取消會讓上面的 collect 丟 CancellationException，直接跳出 channelFlow；
        // 就算取消剛好發生在 collect 返回之後、這行 throw 之前，retryWhen 第一行的 ensureActive() 會先停下（delay 也會丟 CancellationException），所以一樣不會重連
        throw ServerClosed(closeCode)
    }

    private companion object {
        // 要跟 server 的 wsPingPeriod 一致（server/internal/handler/ws.go）
        const val PING_INTERVAL_SECONDS = 25L

        val AUTH_ERROR_CODES = setOf("ws_auth_failed", "ws_auth_expired")
    }
}
