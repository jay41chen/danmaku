package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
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
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.TimeUnit

// 真的 OkHttpClient + MockWebServer，檢查 server 實際收到的 Authorization header 和 /refresh 次數
class AccessTokenInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryAccountLocalDataSource
    private lateinit var client: OkHttpClient

    // 固定「現在」；token 的 expiresAt 都用 now 加減秒數算出來
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)

    // server 收到的 (path, Authorization) 紀錄，thread-safe
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private var refreshResponse: () -> MockResponse = { refreshOk() }

    private fun refreshOk(delayMs: Long = 0) = MockResponse.Builder().code(200)
        .body("""{"access_token":"new-access","token_type":"Bearer","expires_in":900,"refresh_token":"new-refresh"}""")
        .bodyDelay(delayMs, TimeUnit.MILLISECONDS)
        .build()

    private fun refreshCount() = seen.count { it.first == "/refresh" }

    private fun meAuths() = seen.filter { it.first == "/me" }.map { it.second }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                seen.add(path to request.headers["Authorization"])
                return if (path == "/refresh") refreshResponse() else MockResponse.Builder().code(200).build()
            }
        }
        server.start()
        localSource = InMemoryAccountLocalDataSource()
        val sessionManager = TokenSessionManager(
            createTokenApi(server.url("/")),
            localSource,
            clock,
        )
        client = OkHttpClient.Builder()
            .addInterceptor(AccessTokenInterceptor(localSource, sessionManager, clock))
            .build()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun call(builder: Request.Builder = Request.Builder()) {
        client.newCall(builder.url(server.url("/me")).build()).execute().close()
    }

    // 距離過期還剩 remaining 的 token（負數 = 已過期）
    private fun saveTokenExpiringIn(remaining: Duration) {
        localSource.set(account(1, "access-abc", "refresh-xyz", now.plus(remaining).toEpochMilli()))
    }

    @Test
    fun withToken_addsBearerHeader() = runTest {
        saveTokenExpiringIn(Duration.ofMinutes(14))
        call()
        assertEquals(listOf("Bearer access-abc"), meAuths())
    }

    @Test
    fun withoutToken_noAuthorizationHeader() = runTest {
        call()
        assertEquals(listOf<String?>(null), meAuths())
        assertEquals(0, refreshCount())
    }

    // header() 要取代而不是 addHeader() 附加，否則會送出兩個 Authorization
    @Test
    fun existingAuthorizationHeader_isReplacedNotAppended() = runTest {
        saveTokenExpiringIn(Duration.ofMinutes(14))
        call(Request.Builder().header("Authorization", "Bearer stale"))
        val values = server.takeRequest().headers.values("Authorization")
        assertEquals(listOf("Bearer access-abc"), values)
    }

    @Test
    fun farFromExpiry_noRefresh_usesOldToken() = runTest {
        saveTokenExpiringIn(Duration.ofMinutes(14))
        call()
        assertEquals(1, server.requestCount)
        assertEquals(0, refreshCount())
        assertEquals(listOf("Bearer access-abc"), meAuths())
    }

    @Test
    fun nearExpiry_refreshesOnce_usesAndSavesNewToken() = runTest {
        saveTokenExpiringIn(Duration.ofSeconds(30))
        call()
        assertEquals(1, refreshCount())
        assertEquals(listOf("Bearer new-access"), meAuths())
        assertEquals("new-access", localSource.current()!!.token.accessToken)
    }

    @Test
    fun alreadyExpired_refreshes() = runTest {
        saveTokenExpiringIn(Duration.ofMinutes(-5))
        call()
        assertEquals(1, refreshCount())
        assertEquals(listOf("Bearer new-access"), meAuths())
    }

    // 邊界：剩 60 秒（含）就 refresh
    @Test
    fun exactlyAtMargin_refreshes() = runTest {
        saveTokenExpiringIn(Duration.ofSeconds(60))
        call()
        assertEquals(1, refreshCount())
        assertEquals(listOf("Bearer new-access"), meAuths())
    }

    @Test
    fun justOutsideMargin_noRefresh() = runTest {
        saveTokenExpiringIn(Duration.ofSeconds(61))
        call()
        assertEquals(0, refreshCount())
        assertEquals(listOf("Bearer access-abc"), meAuths())
    }

    // refresh 換不到（503）→ 照帶舊的讓 server 判斷（Q798 A），token 不能被清掉
    @Test
    fun nearExpiry_refreshFails_usesOldToken_keepsToken() = runTest {
        saveTokenExpiringIn(Duration.ofSeconds(30))
        refreshResponse = { MockResponse.Builder().code(503).build() }
        call()
        assertEquals(1, refreshCount())
        assertEquals(listOf("Bearer access-abc"), meAuths())
        assertEquals("access-abc", localSource.current()!!.token.accessToken)
    }

    // /refresh 延遲 500ms，確保三個 call 都先讀到舊 token 再排隊等同一把鎖
    @Test
    fun concurrentNearExpiry_onlyOneRefresh_allUseNewToken() = runTest {
        saveTokenExpiringIn(Duration.ofSeconds(30))
        refreshResponse = { refreshOk(delayMs = 500) }
        withContext(Dispatchers.IO) {
            List(3) { async { call() } }.awaitAll()
        }
        assertEquals(1, refreshCount())
        assertEquals(List(3) { "Bearer new-access" }, meAuths())
    }

    // request 已經帶 AccountTag：用 tag 指定帳號的 token，不是目前使用中的帳號
    @Test
    fun requestWithAccountTag_usesThatAccountsToken() = runTest {
        localSource.set(
            account(2, "access-b", "refresh-b", now.plus(Duration.ofMinutes(14)).toEpochMilli()),
            account(1, "access-a", "refresh-a", now.plus(Duration.ofMinutes(14)).toEpochMilli()),
        )
        call(Request.Builder().tag(AccountTag::class.java, AccountTag(1)))
        assertEquals(listOf("Bearer access-a"), meAuths())
    }

    // tag 指定的帳號不存在（已被移除）：不帶 Authorization，也不退回去用目前帳號
    @Test
    fun requestWithAccountTag_missingAccount_noAuthorizationHeader() = runTest {
        localSource.set(account(2, "access-b", "refresh-b", now.plus(Duration.ofMinutes(14)).toEpochMilli()))
        call(Request.Builder().tag(AccountTag::class.java, AccountTag(1)))
        assertEquals(listOf<String?>(null), meAuths())
    }

    // 沒有 tag：用目前使用中（清單第一個）的帳號
    @Test
    fun noTag_usesCurrentAccountToken() = runTest {
        localSource.set(
            account(2, "access-b", "refresh-b", now.plus(Duration.ofMinutes(14)).toEpochMilli()),
            account(1, "access-a", "refresh-a", now.plus(Duration.ofMinutes(14)).toEpochMilli()),
        )
        call()
        assertEquals(listOf("Bearer access-b"), meAuths())
    }

    // tag 指定的帳號快過期：主動 refresh 換的是那個帳號（目前帳號不動）
    @Test
    fun requestWithAccountTag_nearExpiry_refreshesThatAccountOnly() = runTest {
        localSource.set(
            account(2, "access-b", "refresh-b", now.plus(Duration.ofMinutes(14)).toEpochMilli()),
            account(1, "access-a", "refresh-a", now.plus(Duration.ofSeconds(30)).toEpochMilli()),
        )
        call(Request.Builder().tag(AccountTag::class.java, AccountTag(1)))
        assertEquals(listOf("Bearer new-access"), meAuths())
        assertEquals(listOf("2:access-b", "1:new-access"), localSource.snapshot.map { "${it.user.id}:${it.token.accessToken}" })
    }
}
