package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.data.remote.TokenApi
import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.TokenResponse
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections

// 真的 socket、真的 thread：跟 WebSocketEventsTest 一樣用 runBlocking + 真實時間的 withTimeout
class RealtimeManagerTest {

    private companion object {
        const val TIMEOUT_MS = 4_000L

        // 用來斷言「之後沒有再收到東西」的等待時間
        const val QUIET_MS = 300L

        // 測試跑真實時間：寬限時間設短一點；backoff 預設也只等一下
        const val GRACE_MS = 200L
        const val DEFAULT_BACKOFF_MS = 20L

        // 既有測試用的 join 逾時（大到不會碰到）；join 重送的測試用 SHORT_JOIN_TIMEOUT_MS + JOIN_BACKOFF_MS
        const val DEFAULT_JOIN_TIMEOUT_MS = 60_000L
        const val SHORT_JOIN_TIMEOUT_MS = 300L
        const val JOIN_BACKOFF_MS = 50L

        // 房間切換寬限的測試用值（既有測試用 0，行為不變）
        const val ROOM_SWITCH_GRACE_MS = 300L
    }

    // 測試用的前景狀態：預設在前景
    private class FakeAppForegroundSource : AppForegroundSource {
        val state = MutableStateFlow(true)
        override val isForeground: Flow<Boolean> = state
    }

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: MockWebServer
    private lateinit var managerScope: CoroutineScope
    private lateinit var collectorScope: CoroutineScope
    private lateinit var tokenSource: InMemoryAccountLocalDataSource
    private lateinit var fakeTokenApi: FakeTokenApi
    private lateinit var manager: RealtimeManager
    private lateinit var foreground: FakeAppForegroundSource

    // 每次呼叫 backoff 的 attempt 依序記在這裡；backoffMillis 可以在測試裡調整
    private val backoffAttempts: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    @Volatile
    private var backoffMillis = DEFAULT_BACKOFF_MS

    // collector 失敗（例如 roomEvents 還是 TODO()）時讓測試立刻失敗，不用等 timeout
    private val collectorFailure = CompletableDeferred<Unit>()

    // server 端看到的一條連線
    private class ServerConn : WebSocketListener() {
        class Got(val type: String, val payload: JsonObject?) {
            fun field(name: String): String = payload!!.getValue(name).jsonPrimitive.content
        }

        val frames = Channel<Got>(Channel.UNLIMITED)
        val socket = CompletableDeferred<WebSocket>()
        val closed = CompletableDeferred<Int>()
        private val parser = Json

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket.complete(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val obj = parser.parseToJsonElement(text).jsonObject
            frames.trySend(Got(obj.getValue("type").jsonPrimitive.content, obj["payload"] as? JsonObject))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closed.complete(code)
            webSocket.close(code, null)
        }

        suspend fun sendText(text: String) = socket.await().send(text)
    }

    private class FakeTokenApi : TokenApi {
        val refreshCalls = Channel<String>(Channel.UNLIMITED)

        // 不是 null 時，refresh 會停在這裡直到測試放行
        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        // true 時 refresh 回暫時性失敗（沒網路），token 不會變
        @Volatile
        var failRefresh = false

        override suspend fun refresh(request: RefreshRequest): ApiResult<TokenResponse> {
            refreshCalls.trySend(request.refreshToken)
            gate?.await()
            if (failRefresh) return ApiResult.Failure(ApiError.NetworkError)
            return ApiResult.Success(TokenResponse("t2", "r2", 900))
        }

        override suspend fun logout(request: RefreshRequest): ApiResult<Unit> = ApiResult.Success(Unit)
    }

    private class Collected(val events: Channel<ServerFrame>, val job: Job)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // 沒被接住的例外（例如上游失敗跑進 sharing coroutine）讓測試失敗
        managerScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> collectorFailure.completeExceptionally(e) },
        )
        collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tokenSource = InMemoryAccountLocalDataSource()
        fakeTokenApi = FakeTokenApi()
        foreground = FakeAppForegroundSource()
        manager = buildManager(DEFAULT_JOIN_TIMEOUT_MS)
    }

    // join 逾時預設很大，既有的測試不會碰到；join 重送的測試才換短的
    private fun buildManager(joinTimeoutMillis: Long, roomSwitchGraceMillis: Long = 0L) = RealtimeManager(
        okHttp = OkHttpClient(),
        baseUrl = server.url("/").toString(),
        accountSource = tokenSource,
        tokenSessionManager = TokenSessionManager(
            fakeTokenApi,
            tokenSource,
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
        ),
        json = json,
        scope = managerScope,
        foregroundSource = foreground,
        config = RealtimeConfig(
            backoff = { attempt ->
                backoffAttempts.add(attempt)
                backoffMillis
            },
            backgroundGraceMillis = GRACE_MS,
            roomSwitchGraceMillis = roomSwitchGraceMillis,
            resyncDelayMillis = { 0L },
            rateLimitJitterMillis = { 0L },
            joinTimeoutMillis = joinTimeoutMillis,
        ),
    )

    @After
    fun tearDown() {
        collectorScope.cancel()
        managerScope.cancel()
        runCatching { server.close() }
    }

    private fun enqueueConn(): ServerConn {
        val conn = ServerConn()
        server.enqueue(MockResponse.Builder().webSocketUpgrade(conn).build())
        return conn
    }

    // server 收到 upgrade request 後直接切斷 TCP（沒有 close frame、沒有 101）：client 端會收到 onFailure
    // （升級成功之後的連線 MockWebServer 沒辦法從 server 端硬切，所以失敗發生在握手階段）
    private fun enqueueDroppedConn() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
    }

    private fun runWs(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) {
        withTimeout(TIMEOUT_MS) {
            coroutineScope {
                val watcher = launch { collectorFailure.await() }
                block()
                watcher.cancel()
            }
        }
    }

    private fun collectRoom(room: String): Collected {
        val events = Channel<ServerFrame>(Channel.UNLIMITED)
        val job = collectorScope.launch {
            try {
                manager.roomEvents(room).collect { events.send(it) }
                events.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                events.close(e)
                collectorFailure.completeExceptionally(e)
            }
        }
        return Collected(events, job)
    }

    private suspend fun ServerConn.expect(type: String): ServerConn.Got {
        val got = frames.receive()
        assertEquals(type, got.type)
        return got
    }

    private suspend fun ServerConn.assertQuiet() {
        assertNull(withTimeoutOrNull(QUIET_MS) { frames.receive() }?.type)
    }

    // 等到 server 收到第 count 個連線請求（含被切斷的）
    private suspend fun awaitRequestCount(count: Int) {
        while (server.requestCount < count) delay(10)
    }

    private fun joinOk(room: String) = """{"type":"join_ok","payload":{"room":"$room"}}"""
    private fun leaveOk(room: String) = """{"type":"leave_ok","payload":{"room":"$room"}}"""
    private fun messageText(id: Int) =
        """{"type":"message","payload":{"id":$id,"user_id":3,"username":"amy","content":"hi","created_at":"2026-12-01T00:00:00Z"}}"""

    private fun expectedMessage(id: Int) = ServerFrame.NewMessage(Message(id = id.toLong(), userId = 3, username = "amy", content = "hi"))

    // 驗證訪客 collect 時，server 收到 join、沒有 auth
    @Test
    fun guestCollects_serverReceivesJoin_noAuth() = runWs {
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            assertEquals("A", conn.expect("join").field("room"))
            conn.assertQuiet()
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證登入時，server 先收到 auth（帶 token）再收到 join
    @Test
    fun loggedIn_serverReceivesAuthThenJoin() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            assertEquals("t1", conn.expect("auth").field("token"))
            assertEquals("A", conn.expect("join").field("room"))
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證 join_ok 之後的 message 會依序從 roomEvents 收到
    @Test
    fun joinOkThenMessage_roomEventsEmitsJoinOkThenNewMessage() = runWs {
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("join")
            conn.sendText(joinOk("A"))
            conn.sendText(messageText(7))
            assertEquals(ServerFrame.JoinOk("A"), collected.events.receive())
            assertEquals(expectedMessage(7), collected.events.receive())
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證切房：server 還沒回 leave_ok / join_ok 之前送的 message 屬於舊房間，B 不能收到
    // （B 先開始 collect、再取消 A：只有一個人 collect 時 WhileSubscribed() 會立刻斷線，寬限時間是 B3 的事）
    @Test
    fun roomSwitch_messageBeforeJoinOkOfB_notDeliveredToB() = runWs {
        val conn = enqueueConn()
        val a = collectRoom("A")
        // 等 A 的 join 到 server 才開始 collect B，不然兩個房間會合併成只送 join B
        conn.expect("join")
        val b = collectRoom("B")
        try {
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            // 等 B 的 leave / join 到 server：之後送的 message 是 server 還在 A 的時候送的
            conn.expect("leave")
            assertEquals("B", conn.expect("join").field("room"))
            a.job.cancelAndJoin()
            conn.sendText(messageText(1))
            conn.sendText(leaveOk("A"))
            conn.sendText(joinOk("B"))
            conn.sendText(messageText(2))
            assertEquals(ServerFrame.JoinOk("B"), b.events.receive())
            assertEquals(expectedMessage(2), b.events.receive())
        } finally {
            a.job.cancelAndJoin()
            b.job.cancelAndJoin()
        }
    }

    // 驗證 B 已經設好之後 A 才結束，A 的 onCompletion 不會把房間洗成 null（server 不會收到多的 leave）
    @Test
    fun roomSwitch_aCompletesAfterB_serverReceivesNoExtraLeave() = runWs {
        val conn = enqueueConn()
        val a = collectRoom("A")
        assertEquals("A", conn.expect("join").field("room"))
        val b = collectRoom("B")
        try {
            conn.expect("leave")
            assertEquals("B", conn.expect("join").field("room"))
            a.job.cancelAndJoin()
            conn.assertQuiet()
        } finally {
            a.job.cancelAndJoin()
            b.job.cancelAndJoin()
        }
    }

    // 驗證連線中 token 換了，server 收到第二個 auth（帶新 token）
    @Test
    fun tokenChangesWhileConnected_serverReceivesSecondAuth() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            tokenSource.set(account(1, "t3", "r3"))
            assertEquals("t3", conn.expect("auth").field("token"))
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證切換帳號（目前帳號換成另一個人）：token 變了，同一條 socket 收到第二個 auth（帶新帳號的 token），不重連
    @Test
    fun switchAccount_serverReceivesSecondAuthOnSameSocket() = runWs {
        tokenSource.set(account(1, "t1", "r1"), account(2, "t2x", "r2x"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            assertEquals("t1", conn.expect("auth").field("token"))
            conn.expect("join")
            tokenSource.set(account(2, "t2x", "r2x"), account(1, "t1", "r1"))
            assertEquals("t2x", conn.expect("auth").field("token"))
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證登出（token 變 null）：舊連線被關掉、開第二條連線，只送 join 不送 auth；而且不算失敗（backoff 沒被呼叫）
    @Test
    fun logout_reconnectsAsGuest() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val first = enqueueConn()
        val second = enqueueConn()
        val collected = collectRoom("A")
        try {
            first.expect("auth")
            first.expect("join")
            tokenSource.set()
            assertEquals(1000, first.closed.await())
            assertEquals("A", second.expect("join").field("room"))
            second.assertQuiet()
            // 登出是正常操作不是失敗：backoff 完全沒被呼叫
            assertEquals(emptyList<Int>(), backoffAttempts.toList())
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證 server 回 ws_auth_expired：用送出去的那個 token 去 refresh，拿到新 token 後 server 收到新的 auth
    @Test
    fun authExpired_refreshesThenSendsNewAuth() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r1", fakeTokenApi.refreshCalls.receive())
            assertEquals("t2", conn.expect("auth").field("token"))
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證 server 拒絕 auth、refresh 成功後新 auth 又被拒絕（中間沒有 AuthOk）：只 refresh 一次，不會無限迴圈
    @Test
    fun authRejectedTwiceWithoutAuthOk_refreshesOnlyOnce() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r1", fakeTokenApi.refreshCalls.receive())
            assertEquals("t2", conn.expect("auth").field("token"))
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            // 等一段時間，確認沒有第二次 refresh
            assertNull(withTimeoutOrNull(QUIET_MS) { fakeTokenApi.refreshCalls.receive() })
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證中間收到 AuthOk 之後，再被拒絕時又可以 refresh
    @Test
    fun authOkBetweenRejections_refreshesAgain() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r1", fakeTokenApi.refreshCalls.receive())
            assertEquals("t2", conn.expect("auth").field("token"))
            conn.sendText("""{"type":"auth_ok","payload":{}}""")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r2", fakeTokenApi.refreshCalls.receive())
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證 refresh 失敗（沒網路）時額度會還回去：之後拿到新 token、新 auth 又被拒絕，可以再 refresh
    @Test
    fun refreshFailed_quotaReturned_refreshesAgainAfterNewToken() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        fakeTokenApi.failRefresh = true
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r1", fakeTokenApi.refreshCalls.receive())
            // 失敗時 token 沒變 → 不會送新 auth
            conn.assertQuiet()
            // 新 token 進來（例如 HTTP 那邊 refresh 成功）→ 送新 auth，又被拒絕 → 額度已還，可以再 refresh
            tokenSource.set(account(1, "t3", "r3"))
            assertEquals("t3", conn.expect("auth").field("token"))
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r3", fakeTokenApi.refreshCalls.receive())
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證最後一個 collector 取消時，server 看到連線關閉
    @Test
    fun lastCollectorCancels_serverSeesClose() = runWs {
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("join")
            collected.job.cancelAndJoin()
            assertEquals(1000, conn.closed.await())
            // 沒人訂閱了：不會重連
            delay(QUIET_MS)
            assertEquals(1, server.requestCount)
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證等 backoff 時最後一個 collector 離開：之後不會重連
    @Test
    fun collectorLeavesDuringBackoff_noReconnect() = runWs {
        backoffMillis = 300L
        enqueueDroppedConn()
        enqueueConn()
        val a = collectRoom("A")
        try {
            awaitRequestCount(1)
            a.job.cancelAndJoin()
            // 超過 backoff（300 ms）：若 delay 之後還會重連，這時早就連了
            delay(backoffMillis + QUIET_MS)
            assertEquals(1, server.requestCount)
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證連線被 server 直接切斷（沒有 close frame）：沒有未接住的例外；不用重新訂閱，manager 自己重連、送 join
    @Test
    fun socketFailure_noCrash_reconnectsWithoutResubscribe() = runWs {
        enqueueDroppedConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            assertEquals("A", second.expect("join").field("room"))
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 server 正常關閉：不用重新訂閱，manager 自己重連、送 join
    @Test
    fun serverClosesNormally_reconnectsWithoutResubscribe() = runWs {
        val first = enqueueConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            first.expect("join")
            first.socket.await().close(1000, null)
            assertEquals("A", second.expect("join").field("room"))
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證連續兩次失敗：backoff 依序以 attempt 0、1 被呼叫，然後連上
    @Test
    fun twoConsecutiveFailures_backoffCalledWithAttempts0And1() = runWs {
        enqueueDroppedConn()
        enqueueDroppedConn()
        val third = enqueueConn()
        val a = collectRoom("A")
        try {
            assertEquals("A", third.expect("join").field("room"))
            assertEquals(listOf(0, 1), backoffAttempts.toList())
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證失敗後連上並收到 join_ok，之後被 server 正常關閉：重連，而且失敗次數已歸 0（下一次 backoff 的 attempt 是 0）
    @Test
    fun failureThenJoinOkThenServerClose_reconnectsAndBackoffResetsToZero() = runWs {
        enqueueDroppedConn()
        val second = enqueueConn()
        val third = enqueueConn()
        val a = collectRoom("A")
        try {
            second.expect("join")
            second.sendText(joinOk("A"))
            // 收到下游的 JoinOk 時，上游已經把失敗次數歸 0
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            second.socket.await().close(1000, null)
            assertEquals("A", third.expect("join").field("room"))
            assertEquals(listOf(0, 0), backoffAttempts.toList())
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 socket 開了但沒收到 JoinOk 仍算失敗：其他 frame 也不會歸零，backoff 的 attempt 是 0、1
    @Test
    fun socketOpenedWithoutJoinOk_stillCountsAsFailure() = runWs {
        val first = enqueueConn()
        val second = enqueueConn()
        val third = enqueueConn()
        val a = collectRoom("A")
        try {
            first.expect("join")
            first.socket.await().close(1000, null)
            second.expect("join")
            // 非 JoinOk 的 frame 不會讓失敗次數歸零
            second.sendText(messageText(1))
            second.socket.await().close(1000, null)
            assertEquals("A", third.expect("join").field("room"))
            assertEquals(listOf(0, 1), backoffAttempts.toList())
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證進背景超過寬限時間：server 看到連線關閉；回前景開新連線、對同一間房送 join，原本的 collector 收到新的 join_ok
    @Test
    fun backgroundLongerThanGrace_closes_foregroundReconnectsAndRejoins() = runWs {
        val first = enqueueConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            first.expect("join")
            first.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            foreground.state.value = false
            assertEquals(1000, first.closed.await())
            foreground.state.value = true
            assertEquals("A", second.expect("join").field("room"))
            second.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證進背景的時間比寬限時間短就回前景：連線沒被關、也沒開第二條
    @Test
    fun backgroundShorterThanGrace_thenForeground_noCloseNoSecondConnection() = runWs {
        val first = enqueueConn()
        enqueueConn()
        val a = collectRoom("A")
        try {
            first.expect("join")
            foreground.state.value = false
            delay(GRACE_MS / 4)
            foreground.state.value = true
            // 等超過寬限時間，確認原本會在這時候執行的關閉沒有發生
            delay(QUIET_MS)
            assertFalse(first.closed.isCompleted)
            assertEquals(1, server.requestCount)
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證失敗後在等 backoff 時進背景：寬限時間過後不會重連；回前景才連
    @Test
    fun failureThenBackground_noReconnectWhileInBackground() = runWs {
        backoffMillis = 600L
        enqueueDroppedConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            awaitRequestCount(1)
            foreground.state.value = false
            // 超過 backoff（600 ms）：若沒有被背景擋住，這時早就重連了
            delay(backoffMillis + QUIET_MS)
            assertEquals(1, server.requestCount)
            foreground.state.value = true
            assertEquals("A", second.expect("join").field("room"))
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 refresh 做到一半最後一個 collector 離開（socket 被取消），refresh 還是會做完、新 token 存進本機
    @Test
    fun refreshInFlight_lastCollectorCancels_refreshStillSavesToken() = runWs {
        tokenSource.set(account(1, "t1", "r1"))
        val gate = CompletableDeferred<Unit>()
        fakeTokenApi.gate = gate
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            conn.sendText("""{"type":"error","payload":{"code":"ws_auth_expired","message":"x"}}""")
            assertEquals("r1", fakeTokenApi.refreshCalls.receive())
            a.job.cancelAndJoin()
            // socket 已經被關掉了，refresh 才放行
            conn.closed.await()
            gate.complete(Unit)
            while (tokenSource.current()?.token?.accessToken != "t2") delay(20)
        } finally {
            gate.complete(Unit)
            a.job.cancelAndJoin()
        }
    }

    // 驗證同一間房有兩個 collector：其中一個取消，server 不會收到 leave，另一個還收得到訊息
    @Test
    fun twoCollectorsSameRoom_oneCancels_noLeave_otherStillReceives() = runWs {
        val conn = enqueueConn()
        val a1 = collectRoom("A")
        val a2 = collectRoom("A")
        try {
            assertEquals("A", conn.expect("join").field("room"))
            // 也順便等 a2 的訂閱生效
            conn.assertQuiet()
            a1.job.cancelAndJoin()
            conn.assertQuiet()
            conn.sendText(joinOk("A"))
            conn.sendText(messageText(5))
            assertEquals(ServerFrame.JoinOk("A"), a2.events.receive())
            assertEquals(expectedMessage(5), a2.events.receive())
        } finally {
            a1.job.cancelAndJoin()
            a2.job.cancelAndJoin()
        }
    }

    // 驗證 A、B 先後 collect，B 取消後房間回到 A：server 收到 leave 和 join A，之後 A 收得到訊息
    @Test
    fun aThenB_bCancels_roomFallsBackToA() = runWs {
        val conn = enqueueConn()
        val a = collectRoom("A")
        assertEquals("A", conn.expect("join").field("room"))
        val b = collectRoom("B")
        try {
            conn.expect("leave")
            assertEquals("B", conn.expect("join").field("room"))
            b.job.cancelAndJoin()
            conn.expect("leave")
            assertEquals("A", conn.expect("join").field("room"))
            conn.sendText(leaveOk("B"))
            conn.sendText(joinOk("A"))
            conn.sendText(messageText(9))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            assertEquals(expectedMessage(9), a.events.receive())
        } finally {
            a.job.cancelAndJoin()
            b.job.cancelAndJoin()
        }
    }

    private fun errorText(code: String) = """{"type":"error","payload":{"code":"$code","message":"x"}}"""

    // ---- B3b-2：join 在同一條連線上重送 ----

    private fun useShortJoinTimeout() {
        manager = buildManager(SHORT_JOIN_TIMEOUT_MS)
        backoffMillis = JOIN_BACKOFF_MS
    }

    // 驗證 server 一直不回 join：逾時 + backoff 後再送一次 join，而且前面沒有 leave
    @Test
    fun joinNeverAnswered_clientResendsJoin_withoutLeave() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            assertEquals("A", conn.expect("join").field("room"))
            assertEquals("A", conn.expect("join").field("room"))
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 ws_join_unavailable：第一次 join 失敗、第二次 join_ok，總共 2 個 join，join_ok 之後不再送
    @Test
    fun joinUnavailableThenJoinOk_exactlyTwoJoins_noMoreAfterJoinOk() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            conn.expect("join")
            conn.sendText(errorText("ws_join_unavailable"))
            conn.expect("join")
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            delay(SHORT_JOIN_TIMEOUT_MS * 3)
            assertNull(conn.frames.tryReceive().getOrNull()?.type)
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 Leave 被丟掉：server 回 ws_already_in_room，逾時後 client 要重送 leave + join
    @Test
    fun leaveDropped_alreadyInRoom_clientResendsLeaveAndJoin() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val b = collectRoom("b")
        try {
            assertEquals("b", conn.expect("join").field("room"))
            conn.sendText(joinOk("b"))
            assertEquals(ServerFrame.JoinOk("b"), b.events.receive())
            val c = collectRoom("c")
            try {
                // 第一輪的 leave 和 join(c)：server 假裝 leave 被丟掉，所以 join(c) 回 ws_already_in_room
                conn.expect("leave")
                assertEquals("c", conn.expect("join").field("room"))
                conn.sendText(errorText("ws_already_in_room"))
                // 逾時 + backoff 後：requestedRoom 退回 b → 再送 leave + join(c)
                conn.expect("leave")
                assertEquals("c", conn.expect("join").field("room"))
                conn.sendText(leaveOk("b"))
                conn.sendText(joinOk("c"))
                conn.sendText(messageText(11))
                assertEquals(ServerFrame.JoinOk("c"), c.events.receive())
                assertEquals(expectedMessage(11), c.events.receive())
            } finally {
                c.job.cancelAndJoin()
            }
        } finally {
            b.job.cancelAndJoin()
        }
    }

    // 驗證 ws_room_not_found：不再重送 join
    @Test
    fun roomNotFound_noResend() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            conn.expect("join")
            conn.sendText(errorText("ws_room_not_found"))
            delay(SHORT_JOIN_TIMEOUT_MS * 3)
            assertNull(conn.frames.tryReceive().getOrNull()?.type)
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 join_ok 比逾時晚到：client 可以重送一次，但總共最多 2 個 join、絕不送 leave，之後的訊息還收得到
    @Test
    fun lateJoinOk_atMostTwoJoins_neverLeave_messagesStillArrive() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            assertEquals("join", conn.expect("join").type)
            delay(SHORT_JOIN_TIMEOUT_MS * 3 / 2)
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            // 如果 client 已經重送了 join，server 對重送的回 ws_already_in_room
            conn.sendText(errorText("ws_already_in_room"))
            conn.sendText(messageText(21))
            assertEquals(expectedMessage(21), a.events.receive())
            delay(SHORT_JOIN_TIMEOUT_MS * 3)
            val rest = generateSequence { conn.frames.tryReceive().getOrNull() }.map { it.type }.toList()
            assertFalse("不該送 leave：$rest", "leave" in rest)
            assertTrue("join 總數（含第一個）最多 2：$rest", rest.count { it == "join" } <= 1)
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 失敗次數是每一輪自己的：切房間後新房間的退避從第 0 次開始（守 keepInSync 裡 joinFailTimes 放在 collectLatest 內）
    @Test
    fun roomSwitchDuringRetry_backoffRestartsAt0() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        var b: Collected? = null
        try {
            // A 的 join 沒被回答，重送一次 → A 已經失敗過至少一次（backoff attempt 0）
            assertEquals("A", conn.expect("join").field("room"))
            assertEquals("A", conn.expect("join").field("room"))
            b = collectRoom("B")
            conn.expect("leave")
            assertEquals("B", conn.expect("join").field("room"))
            // 切房之後才開始記：B 沒被回答、重送 join → 第一個 backoff 要從 0 開始
            val before = backoffAttempts.size
            assertEquals("B", conn.expect("join").field("room"))
            assertEquals(0, backoffAttempts.toList().drop(before).first())
        } finally {
            a.job.cancelAndJoin()
            b?.job?.cancelAndJoin()
        }
    }

    // 驗證連續 join 失敗次數：不回兩次、第三次 join_ok → 因 join 重送而呼叫的 backoff 是 attempt 0、1
    // （這個測試沒有連線失敗，所以 backoffAttempts 裡只會有 join 重送的呼叫）
    @Test
    fun joinFailCounter_backoffAttemptsAre0Then1() = runWs {
        useShortJoinTimeout()
        val conn = enqueueConn()
        val a = collectRoom("A")
        try {
            conn.expect("join")
            conn.expect("join")
            conn.expect("join")
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            delay(SHORT_JOIN_TIMEOUT_MS * 3)
            assertEquals(listOf(0, 1), backoffAttempts.toList())
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // ---- B3c：離開房間後的連線寬限（roomSwitchGraceMillis）----

    private fun useRoomSwitchGrace() {
        manager = buildManager(DEFAULT_JOIN_TIMEOUT_MS, ROOM_SWITCH_GRACE_MS)
    }

    // 驗證離開 A 後在寬限內進 B：同一條連線先收到 leave、再收到 join B，沒有開新連線、沒有關連線
    @Test
    fun leaveAThenEnterBWithinGrace_sameSocket_leaveThenJoin() = runWs {
        useRoomSwitchGrace()
        val conn = enqueueConn()
        val a = collectRoom("A")
        var b: Collected? = null
        try {
            assertEquals("A", conn.expect("join").field("room"))
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            a.job.cancelAndJoin()
            conn.expect("leave")
            delay(ROOM_SWITCH_GRACE_MS / 3)
            b = collectRoom("B")
            assertEquals("B", conn.expect("join").field("room"))
            assertFalse(conn.closed.isCompleted)
            assertEquals(1, server.requestCount)
        } finally {
            a.job.cancelAndJoin()
            b?.job?.cancelAndJoin()
        }
    }

    // 驗證離開房間超過寬限：寬限內連線還在、過了才關；之後進 B 要開新連線
    @Test
    fun leaveRoomLongerThanGrace_socketClosed_nextRoomOpensNewSocket() = runWs {
        useRoomSwitchGrace()
        val first = enqueueConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        var b: Collected? = null
        try {
            assertEquals("A", first.expect("join").field("room"))
            first.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            a.job.cancelAndJoin()
            delay(ROOM_SWITCH_GRACE_MS / 3)
            assertFalse(first.closed.isCompleted)
            first.closed.await()
            b = collectRoom("B")
            awaitRequestCount(2)
            assertEquals("B", second.expect("join").field("room"))
        } finally {
            a.job.cancelAndJoin()
            b?.job?.cancelAndJoin()
        }
    }

    // 驗證 1→0→1（retry 重新訂閱同一間房）在寬限內：不開新連線，新的 collector 收得到之後的訊息
    // （中間 leave / join 有沒有重送、JoinOk 有沒有重來，這裡不斷言）
    @Test
    fun resubscribeSameRoomWithinGrace_noNewSocket_newCollectorReceivesLaterMessages() = runWs {
        useRoomSwitchGrace()
        val conn = enqueueConn()
        val a = collectRoom("A")
        var again: Collected? = null
        try {
            assertEquals("A", conn.expect("join").field("room"))
            conn.sendText(joinOk("A"))
            assertEquals(ServerFrame.JoinOk("A"), a.events.receive())
            a.job.cancelAndJoin()
            again = collectRoom("A")
            // 新 collector 何時真的訂閱到 roomFrames 不確定（replay = 0，訂閱前送的會掉），所以重複送直到它收到第一則 NewMessage
            val received = withTimeout(TIMEOUT_MS) {
                var n = 1
                var got: ServerFrame? = null
                while (got == null) {
                    conn.sendText(messageText(n))
                    got = withTimeoutOrNull(50) {
                        var frame = again.events.receive()
                        while (frame !is ServerFrame.NewMessage) frame = again.events.receive()
                        frame
                    }
                    if (got == null) n++
                }
                got to n
            }
            assertEquals(expectedMessage(received.second), received.first)
            assertEquals(1, server.requestCount)
            assertFalse(conn.closed.isCompleted)
        } finally {
            a.job.cancelAndJoin()
            again?.job?.cancelAndJoin()
        }
    }
}
