package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.TokenApi
import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.TokenResponse
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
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
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

// 真的 socket、真的 thread：跟 WebSocketEventsTest 一樣用 runBlocking + 真實時間的 withTimeout
class RealtimeManagerTest {

    private companion object {
        const val TIMEOUT_MS = 4_000L

        // 用來斷言「之後沒有再收到東西」的等待時間
        const val QUIET_MS = 300L
    }

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: MockWebServer
    private lateinit var managerScope: CoroutineScope
    private lateinit var collectorScope: CoroutineScope
    private lateinit var tokenSource: CountingTokenSource
    private lateinit var fakeTokenApi: FakeTokenApi
    private lateinit var manager: RealtimeManager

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

    // 數有幾個人正在 collect token：manager 的同步 coroutine 還活著就 > 0，用來觀察 oneSocket 有沒有結束
    private class CountingTokenSource(
        private val inner: InMemoryTokenLocalDataSource = InMemoryTokenLocalDataSource(),
    ) : TokenLocalDataSource by inner {
        val collectors = AtomicInteger(0)

        override val token: Flow<AuthToken?> = inner.token
            .onStart { collectors.incrementAndGet() }
            .onCompletion { collectors.decrementAndGet() }
    }

    private class FakeTokenApi : TokenApi {
        val refreshCalls = Channel<String>(Channel.UNLIMITED)

        // 不是 null 時，refresh 會停在這裡直到測試放行
        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun refresh(request: RefreshRequest): ApiResult<TokenResponse> {
            refreshCalls.trySend(request.refreshToken)
            gate?.await()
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
        tokenSource = CountingTokenSource()
        fakeTokenApi = FakeTokenApi()
        manager = RealtimeManager(
            okHttp = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            tokenSource = tokenSource,
            tokenSessionManager = TokenSessionManager(
                fakeTokenApi,
                tokenSource,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
            ),
            json = json,
            scope = managerScope,
        )
    }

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

    // 等到沒人 collect token = oneSocket 的同步 coroutine 已經結束
    private suspend fun awaitSyncStopped() {
        while (tokenSource.collectors.get() != 0) delay(20)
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
        tokenSource.save(AuthToken("t1", "r1", 0L))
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
        tokenSource.save(AuthToken("t1", "r1", 0L))
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("auth")
            conn.expect("join")
            tokenSource.save(AuthToken("t3", "r3", 0L))
            assertEquals("t3", conn.expect("auth").field("token"))
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證登出（token 變 null）：舊連線被關掉、開第二條連線，只送 join 不送 auth
    @Test
    fun logout_reconnectsAsGuest() = runWs {
        tokenSource.save(AuthToken("t1", "r1", 0L))
        val first = enqueueConn()
        val second = enqueueConn()
        val collected = collectRoom("A")
        try {
            first.expect("auth")
            first.expect("join")
            tokenSource.clear()
            assertEquals(1000, first.closed.await())
            assertEquals("A", second.expect("join").field("room"))
            second.assertQuiet()
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證 server 回 ws_auth_expired：用送出去的那個 token 去 refresh，拿到新 token 後 server 收到新的 auth
    @Test
    fun authExpired_refreshesThenSendsNewAuth() = runWs {
        tokenSource.save(AuthToken("t1", "r1", 0L))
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

    // 驗證最後一個 collector 取消時，server 看到連線關閉
    @Test
    fun lastCollectorCancels_serverSeesClose() = runWs {
        val conn = enqueueConn()
        val collected = collectRoom("A")
        try {
            conn.expect("join")
            collected.job.cancelAndJoin()
            assertEquals(1000, conn.closed.await())
        } finally {
            collected.job.cancelAndJoin()
        }
    }

    // 驗證連線被 server 直接切斷（沒有 close frame）：沒有未接住的例外；所有人離開後再 collect 會開新連線、送 join
    @Test
    fun socketFailure_noCrash_nextSubscriptionReconnects() = runWs {
        enqueueDroppedConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            // 等失敗發生；上游結束了（失敗被 catch 吞掉），sharing coroutine 還活著；有沒有未接住的例外由 managerScope 的 handler 判定
            delay(QUIET_MS)
            a.job.cancelAndJoin()
            val again = collectRoom("A")
            try {
                assertEquals("A", second.expect("join").field("room"))
            } finally {
                again.job.cancelAndJoin()
            }
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 server 正常關閉：oneSocket 會結束（同步 coroutine 被取消）；之後再 collect 會開新連線、送 join
    @Test
    fun serverClosesNormally_oneSocketEnds_nextSubscriptionReconnects() = runWs {
        val first = enqueueConn()
        val second = enqueueConn()
        val a = collectRoom("A")
        try {
            first.expect("join")
            first.socket.await().close(1000, null)
            // collector 還在，但沒人再 collect token：同步 coroutine 已經結束
            awaitSyncStopped()
            a.job.cancelAndJoin()
            val again = collectRoom("A")
            try {
                assertEquals("A", second.expect("join").field("room"))
            } finally {
                again.job.cancelAndJoin()
            }
        } finally {
            a.job.cancelAndJoin()
        }
    }

    // 驗證 refresh 做到一半最後一個 collector 離開（socket 被取消），refresh 還是會做完、新 token 存進本機
    @Test
    fun refreshInFlight_lastCollectorCancels_refreshStillSavesToken() = runWs {
        tokenSource.save(AuthToken("t1", "r1", 0L))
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
            while (tokenSource.get()?.accessToken != "t2") delay(20)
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
}
