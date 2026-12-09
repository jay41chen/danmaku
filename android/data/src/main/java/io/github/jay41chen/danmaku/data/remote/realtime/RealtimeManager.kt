package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.di.BaseUrl
import io.github.jay41chen.danmaku.data.di.TokenClient
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

// 全 app 共用的一條即時連線（ADR 0028）：有人 collect roomEvents 時開連線、都沒人時關
@Singleton
internal class RealtimeManager @Inject constructor(
    @param:TokenClient private val okHttp: OkHttpClient,
    @BaseUrl baseUrl: String,
    private val tokenSource: TokenLocalDataSource,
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

    // replay = 0：晚來的人不會收到舊的 frame；WhileSubscribed() 的寬限時間（切房時要不要先不斷線）等 B3 決定，見 ADR 0028
    // 前景 / 背景的切換在 foregroundGatedFrames() 裡處理，roomSubscribers 不受影響（所以回前景時新連線會重送 join）
    private val roomFrames: SharedFlow<RoomFrame> =
        foregroundGatedFrames().shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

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
    private class ServerClosed : Exception()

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
                when (cause) {
                    // 登出是正常操作不是失敗：立刻重連、不 backoff、計數不變
                    is ReconnectAsGuest -> {}
                    else -> {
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

    // 一條連線的完整生命週期；每次 collect 開一條新連線，連線結束 flow 就結束
    private fun oneSocket(): Flow<RoomFrame> = channelFlow {
        // 同步的 coroutine 和收 frame 的 handler 都會碰它，用 StateFlow 確保跨 thread 看得到最新值；新連線從空狀態開始
        val socketState = MutableStateFlow(SocketState(sentToken = null, requestedRoom = null))
        // 只在下面的 collect lambda 裡讀寫（同一個 coroutine、依序執行），不用同步
        var confirmedRoom: String? = null
        // 同步 coroutine 永遠不會自己結束；要留著 Job，socket 結束時才能取消它
        var syncJob: Job? = null

        // 這個 collect 被取消時，callbackFlow 停在 awaitClose 的地方被取消 → 執行 awaitClose 的 lambda → socket.close(1000)（見 WebSocketEvents.kt）
        wsClient.webSocketEvents(request).collect { event ->
            when (event) {
                is SocketEvent.Opened -> syncJob = launch {
                    val socket = event.socket
                    // level-triggered：token 或想要的房間任一改變就重跑 reconcile，不管是哪個事件造成的；
                    // 新連線的 SocketState 是空的，所以會重送 auth / join
                    combine(
                        tokenSource.token.map { it?.accessToken },
                        roomSubscribers.map { it.lastOrNull() },
                    ) { token, room -> DesiredState(token, room) }
                        .distinctUntilChanged()
                        .collect { desired ->
                            when (val plan = reconcile(desired, socketState.value)) {
                                // 變回訪客沒有 logout frame：丟出去讓 connection() 的 retry 關掉這條、重開一條
                                // 子 coroutine 失敗 → 父 channelFlow 被取消 → 連帶取消兄弟：正在 collect 的 webSocketEvents（見上方 collect）
                                ReconcilePlan.Reconnect -> throw ReconnectAsGuest()
                                is ReconcilePlan.Send -> {
                                    plan.frames.forEach { socket.send(it.encode(json)) }
                                    socketState.value = plan.next
                                }
                            }
                        }
                }

                is SocketEvent.TextReceived -> {
                    // 解不出來的 frame 直接略過（data 層不用 Android Log；也絕不能把 token 印出來）
                    val frame = decodeServerFrame(json, event.text) ?: return@collect

                    if (frame is ServerFrame.Error && frame.code in AUTH_ERROR_CODES) {
                        // token 被 server 拒絕：換新的。新 token 會從 tokenSource.token 流回來，reconcile 就會送 auth；
                        // refresh 失敗時連線維持訪客（backoff 重試是 B3）；refresh token 也失效時 token 被清成 null → Reconnect
                        // 在這個當下讀 sentToken（不是在 launch 裡讀）：launch 執行時 socketState 可能已經變了
                        val sentToken = socketState.value.sentToken
                        // 用 app scope 而不是 channelFlow 的 scope：socket 隨時可能被取消（最後一個 collector 離開、重連、失敗）；
                        // refresh 做到一半被取消，若 server 已輪替 refresh token 但還沒存到本機，下次會拿舊的去 refresh，被 server 當成盜用而撤銷全部 session
                        if (sentToken != null) scope.launch { tokenSessionManager.refresh(sentToken) }
                    }

                    // 先套用 frame 再標記房間：JoinOk(B) 要標成 B，B2c 靠它知道該重抓歷史
                    confirmedRoom = nextConfirmedRoom(confirmedRoom, frame)

                    // 只有跟房間有關的 frame 往下游送；其他（AuthOk、LeaveOk、Error、Other）在這裡處理完或略過
                    when (frame) {
                        is ServerFrame.NewMessage,
                        is ServerFrame.UserHidden,
                        is ServerFrame.Resync,
                        is ServerFrame.JoinOk -> send(RoomFrame(confirmedRoom, frame))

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
        // 就算取消剛好發生在 collect 返回之後、這行 throw 之前，retryWhen 的 delay 在已取消的 coroutine 上會丟 CancellationException，所以一樣不會重連
        throw ServerClosed()
    }

    private companion object {
        // 要跟 server 的 wsPingPeriod 一致（server/internal/handler/ws.go）
        const val PING_INTERVAL_SECONDS = 25L

        val AUTH_ERROR_CODES = setOf("ws_auth_failed", "ws_auth_expired")
    }
}
