package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.createTokenApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class TokenSessionManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryTokenLocalDataSource
    private lateinit var sessionManager: TokenSessionManager
    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryTokenLocalDataSource()
        sessionManager = TokenSessionManager(
            createTokenApi(server.url("/")),
            localSource,
            fixedClock,
            Json { ignoreUnknownKeys = true },
        )
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private suspend fun saveOldToken() {
        localSource.save(AuthToken("old-access", "old-refresh", 0L))
    }

    private fun successResponse(delayMs: Long = 0): MockResponse =
        MockResponse.Builder()
            .code(200)
            .body("""{"access_token":"new-access","token_type":"Bearer","expires_in":900,"refresh_token":"new-refresh"}""")
            .bodyDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()

    @Test
    fun noLocalToken_returnsNull_noRequest() = runTest {
        assertNull(sessionManager.refresh("old-access"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun localTokenAlreadyNewer_returnsLocal_noRequest() = runTest {
        saveOldToken()
        val result = sessionManager.refresh("some-older-access")
        assertEquals("old-access", result!!.accessToken)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun success_returnsAndSavesNewToken() = runTest {
        saveOldToken()
        server.enqueue(successResponse())
        val result = sessionManager.refresh("old-access")
        assertNotNull(result)
        assertEquals("new-access", result!!.accessToken)
        assertEquals("new-refresh", result.refreshToken)
        assertEquals(fixedClock.millis() + 900_000L, result.expiresAtMillis)
        assertEquals("new-access", localSource.get()!!.accessToken)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/refresh", recorded.url.encodedPath)
        assertTrue(recorded.body!!.utf8().contains("old-refresh"))
    }

    @Test
    fun unauthorized_returnsNull_andClearsToken() = runTest {
        saveOldToken()
        server.enqueue(
            MockResponse.Builder().code(401)
                .body("""{"error":{"code":"invalid_refresh_token","message":"x"}}""").build()
        )
        assertNull(sessionManager.refresh("old-access"))
        assertNull(localSource.get())
    }

    @Test
    fun unavailable503_returnsNull_keepsToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(503).build())
        assertNull(sessionManager.refresh("old-access"))
        assertEquals("old-access", localSource.get()!!.accessToken)
    }

    @Test
    fun networkFailure_returnsNull_keepsToken() = runTest {
        saveOldToken()
        server.close()
        assertNull(sessionManager.refresh("old-access"))
        assertEquals("old-access", localSource.get()!!.accessToken)
    }

    // response 延遲 500ms，讓第二個呼叫一定卡在 mutex 上；只 enqueue 一個 response
    @Test
    fun concurrentRefresh_onlyOneRequest_bothGetSameToken() = runTest {
        saveOldToken()
        server.enqueue(successResponse(delayMs = 500))
        val results = withContext(Dispatchers.Default) {
            listOf(
                async { sessionManager.refresh("old-access") },
                async { sessionManager.refresh("old-access") },
            ).awaitAll()
        }
        assertEquals(1, server.requestCount)
        assertEquals(listOf("new-access", "new-access"), results.map { it?.accessToken })
    }

    // ---- logout ----

    private fun saveToken(access: String, refresh: String) = runBlocking {
        localSource.save(AuthToken(access, refresh, 0L))
    }

    @Test
    fun logout_noLocalToken_noRequest() = runTest {
        sessionManager.logout()
        assertEquals(0, server.requestCount)
        assertNull(localSource.get())
    }

    @Test
    fun logout_204_clearsTokenAndSendsRefreshToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(204).build())
        sessionManager.logout()
        assertNull(localSource.get())
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/logout", recorded.url.encodedPath)
        assertEquals("""{"refresh_token":"old-refresh"}""", recorded.body!!.utf8())
    }

    @Test
    fun logout_500_stillClearsToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(500).build())
        sessionManager.logout()
        assertNull(localSource.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun logout_networkFailure_stillClearsToken() = runTest {
        saveOldToken()
        server.close()
        sessionManager.logout()
        assertNull(localSource.get())
    }

    // /logout 卡住時取消：本機要已經清掉（先清再打 API）
    @Test
    fun logout_cancelledWhileInFlight_localTokenStillCleared() = runBlocking {
        saveOldToken()
        server.enqueue(
            MockResponse.Builder().code(204).headersDelay(30, TimeUnit.SECONDS).build()
        )
        val job = launch(Dispatchers.Default) { sessionManager.logout() }
        // request 已到 server 才取消，確保取消發生在 API 呼叫進行中
        val received = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertNotNull(received)
        job.cancelAndJoin()
        assertNull(localSource.get())
    }

    // Q803：refresh 還在跑時 logout，要等 refresh 存完 v2 才讀，登出後本機為空且 server 收到的是 r2
    @Test
    fun logout_duringRefresh_waitsAndRevokesNewRefreshToken() = runBlocking {
        saveToken("a1", "r1")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/refresh" -> MockResponse.Builder().code(200)
                        .body("""{"access_token":"a2","token_type":"Bearer","expires_in":900,"refresh_token":"r2"}""")
                        .bodyDelay(500, TimeUnit.MILLISECONDS).build()
                    "/logout" -> MockResponse.Builder().code(204).build()
                    else -> MockResponse.Builder().code(404).build()
                }
        }
        withContext(Dispatchers.Default) {
            val refreshJob = async { sessionManager.refresh("a1") }
            // refresh 的 request 已到 server = 它已拿到 mutex
            val refreshReq = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
            assertEquals("/refresh", refreshReq!!.url.encodedPath)
            val logoutJob = launch { sessionManager.logout() }
            refreshJob.await()
            logoutJob.join()
        }
        assertNull(localSource.get())
        val logoutReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/logout", logoutReq.url.encodedPath)
        assertEquals("""{"refresh_token":"r2"}""", logoutReq.body!!.utf8())
    }
}
