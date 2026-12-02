package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.createRefreshApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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

class TokenRefresherTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryTokenLocalDataSource
    private lateinit var refresher: TokenRefresher
    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryTokenLocalDataSource()
        refresher = TokenRefresher(
            createRefreshApi(server.url("/")),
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
        assertNull(refresher.refresh("old-access"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun localTokenAlreadyNewer_returnsLocal_noRequest() = runTest {
        saveOldToken()
        val result = refresher.refresh("some-older-access")
        assertEquals("old-access", result!!.accessToken)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun success_returnsAndSavesNewToken() = runTest {
        saveOldToken()
        server.enqueue(successResponse())
        val result = refresher.refresh("old-access")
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
        assertNull(refresher.refresh("old-access"))
        assertNull(localSource.get())
    }

    @Test
    fun unavailable503_returnsNull_keepsToken() = runTest {
        saveOldToken()
        server.enqueue(MockResponse.Builder().code(503).build())
        assertNull(refresher.refresh("old-access"))
        assertEquals("old-access", localSource.get()!!.accessToken)
    }

    @Test
    fun networkFailure_returnsNull_keepsToken() = runTest {
        saveOldToken()
        server.close()
        assertNull(refresher.refresh("old-access"))
        assertEquals("old-access", localSource.get()!!.accessToken)
    }

    // response 延遲 500ms，讓第二個呼叫一定卡在 mutex 上；只 enqueue 一個 response
    @Test
    fun concurrentRefresh_onlyOneRequest_bothGetSameToken() = runTest {
        saveOldToken()
        server.enqueue(successResponse(delayMs = 500))
        val results = withContext(Dispatchers.Default) {
            listOf(
                async { refresher.refresh("old-access") },
                async { refresher.refresh("old-access") },
            ).awaitAll()
        }
        assertEquals(1, server.requestCount)
        assertEquals(listOf("new-access", "new-access"), results.map { it?.accessToken })
    }
}
