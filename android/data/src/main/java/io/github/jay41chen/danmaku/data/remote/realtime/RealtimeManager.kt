package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.data.di.ApplicationScope
import io.github.jay41chen.danmaku.data.di.BaseUrl
import io.github.jay41chen.danmaku.data.di.TokenClient
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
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
) : RoomEventSource {
    private val request = Request.Builder().url(baseUrl + "ws").build()

    // 目前每個 roomEvents collector 各佔一筆（依訂閱順序）；想要的房間是最後一筆，空 list = 不在任何房
    private val roomSubscribers = MutableStateFlow<List<String>>(emptyList())

    // replay = 0：晚來的人不會收到舊的 frame；WhileSubscribed() 的寬限時間（切房時要不要先不斷線）等 B3 決定，見 ADR 0028
    private val roomFrames: SharedFlow<RoomFrame> =
        connection().shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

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

    // 不是 CancellationException：要讓它被 retry 接住，而不是被當成 collector 取消
    private class ReconnectAsGuest : Exception()

    // B3 會把這裡換成「網路錯誤時 backoff 重連」；目前其他失敗（斷線、upgrade 失敗、token 來源丟例外）由 catch 吞掉，
    // 只讓這一輪上游正常結束：shareIn 的 sharing coroutine 還活著，不會把例外丟給 ApplicationScope 造成 crash；
    // 但房間在上游結束後就收不到事件，要等所有訂閱者都離開、再有人訂閱（WhileSubscribed 的 0→1）才會重開連線
    // channelFlow 取消完後把 ReconnectAsGuest 往下丟，在這裡被接住 → 重新 collect oneSocket() 開新 socket；
    // retry 在 shareIn 上游，訂閱 roomEvents 的人看不到這個例外，roomSubscribers 沒變 → 新 socket 從空的 SocketState 重跑 reconcile、以訪客 join 同一間房
    private fun connection(): Flow<RoomFrame> = oneSocket()
        .retry { it is ReconnectAsGuest }
        // 不吞 CancellationException：catch 對下游取消本來就不會觸發，這裡只接上游的真失敗
        .catch { }

    // 一條連線的完整生命週期；每次 collect 開一條新連線，連線結束 flow 就結束
    private fun oneSocket(): Flow<RoomFrame> = channelFlow {
        // 同步的 coroutine 和收 frame 的 handler 都會碰它，用 StateFlow 確保跨 thread 看得到最新值；新連線從空狀態開始
        val socketState = MutableStateFlow(SocketState(sentToken = null, requestedRoom = null))
        // 只在下面的 collect lambda 裡讀寫（同一個 coroutine、依序執行），不用同步
        var confirmedRoom: String? = null
        // 同步 coroutine 永遠不會自己結束；要留著 Job，socket 結束時才能取消它
        var syncJob: Job? = null

        // 這個 collect 被取消時，callbackFlow 停在 awaitClose 的地方被取消 → 執行 awaitClose 的 lambda → socket.close(1000)（見 WebSocketEvents.kt）
        okHttp.webSocketEvents(request).collect { event ->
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
    }

    private companion object {
        val AUTH_ERROR_CODES = setOf("ws_auth_failed", "ws_auth_expired")
    }
}
