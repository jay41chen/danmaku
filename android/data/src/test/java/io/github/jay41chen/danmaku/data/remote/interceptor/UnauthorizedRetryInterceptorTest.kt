package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.data.local.summary
import io.github.jay41chen.danmaku.data.remote.createTokenApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.TimeUnit

// 組裝方式同 NetworkModule：api client = UnauthorizedRetryInterceptor（外）+ AccessTokenInterceptor（內）；refresh 走另一個沒有它們的 client
class UnauthorizedRetryInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryAccountLocalDataSource
    private lateinit var client: OkHttpClient

    // server 收到的 (path, Authorization) 紀錄，thread-safe
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private var refreshResponse: () -> MockResponse = { refreshOk() }
    // 決定 /me 的回應；預設只接受新 token
    private var meResponse: (String?) -> MockResponse = { auth ->
        MockResponse.Builder().code(if (auth == "Bearer new-access") 200 else 401).build()
    }

    private fun refreshOk(delayMs: Long = 0) = MockResponse.Builder().code(200)
        .body("""{"access_token":"new-access","token_type":"Bearer","expires_in":900,"refresh_token":"new-refresh"}""")
        .bodyDelay(delayMs, TimeUnit.MILLISECONDS)
        .build()

    private fun refreshCount() = seen.count { it.first == "/refresh" }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val auth = request.headers["Authorization"]
                seen.add(path to auth)
                return if (path == "/refresh") refreshResponse() else meResponse(auth)
            }
        }
        server.start()
        localSource = InMemoryAccountLocalDataSource()
        val sessionManager = TokenSessionManager(
            createTokenApi(server.url("/")),
            localSource,
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
        )
        // 這個 clock 在 token 的 expiresAt(0) 之前很久 → 一律「離過期很遠」，不會觸發主動 refresh，只測 401 路徑
        val farFromExpiryClock = Clock.fixed(Instant.ofEpochMilli(-3_600_000L), ZoneOffset.UTC)
        client = OkHttpClient.Builder()
            .addInterceptor(UnauthorizedRetryInterceptor(sessionManager))
            .addInterceptor(AccessTokenInterceptor(localSource, sessionManager, farFromExpiryClock))
            .build()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun saveOldToken() {
        localSource.set(account(1, "old-access", "old-refresh"))
    }

    private fun getMe(): Int =
        client.newCall(Request.Builder().url(server.url("/me")).build()).execute().use { it.code }

    @Test
    fun unauthorized_refreshes_andRetriesWithNewToken() = runTest {
        saveOldToken()
        assertEquals(200, getMe())
        assertEquals(
            listOf("/me" to "Bearer old-access", "/refresh" to null, "/me" to "Bearer new-access"),
            seen.toList(),
        )
    }

    @Test
    fun noToken_401_doesNotRefresh() = runTest {
        assertEquals(401, getMe())
        assertEquals(0, refreshCount())
    }

    // 重送後還是 401 → 不能再 refresh，否則會無限迴圈
    @Test
    fun retryStill401_noSecondRefresh() = runTest {
        saveOldToken()
        meResponse = { MockResponse.Builder().code(401).build() }
        assertEquals(401, getMe())
        assertEquals(1, refreshCount())
        assertEquals(2, seen.count { it.first == "/me" })
    }

    @Test
    fun refreshUnauthorized_returns401_andClearsToken() = runTest {
        saveOldToken()
        refreshResponse = {
            MockResponse.Builder().code(401)
                .body("""{"error":{"code":"invalid_refresh_token","message":"x"}}""").build()
        }
        assertEquals(401, getMe())
        assertNull(localSource.current())
        assertEquals(1, refreshCount())
    }

    // /refresh 延遲 500ms，確保兩個 call 都先拿到 401 再排隊等同一把鎖
    @Test
    fun concurrent401_onlyOneRefresh_bothSucceed() = runTest {
        saveOldToken()
        refreshResponse = { refreshOk(delayMs = 500) }
        val codes = withContext(Dispatchers.IO) {
            listOf(async { getMe() }, async { getMe() }).awaitAll()
        }
        assertEquals(listOf(200, 200), codes)
        assertEquals(1, refreshCount())
    }

    // 401 回來時目前帳號已經切成 B：重送要帶 A 自己的新 token，不是 B 的
    @Test
    fun accountSwitchedWhile401_retryCarriesOriginalAccountsNewToken() = runTest {
        localSource.set(account(1, "old-access", "old-refresh"), account(2, "b-access", "b-refresh"))
        // A 的 request 第一次拿到 401 的同時，使用者切到 B
        meResponse = { auth ->
            if (auth == "Bearer old-access") {
                localSource.set(account(2, "b-access", "b-refresh"), account(1, "old-access", "old-refresh"))
                MockResponse.Builder().code(401).build()
            } else {
                MockResponse.Builder().code(if (auth == "Bearer new-access") 200 else 401).build()
            }
        }
        assertEquals(200, getMe())
        assertEquals(
            listOf("/me" to "Bearer old-access", "/refresh" to null, "/me" to "Bearer new-access"),
            seen.toList(),
        )
        // 只有 A 被換 token，B 維持原本的，而且 B 現在是目前帳號
        assertEquals(listOf("2:b-access", "1:new-access"), localSource.snapshot.summary())
    }
}
