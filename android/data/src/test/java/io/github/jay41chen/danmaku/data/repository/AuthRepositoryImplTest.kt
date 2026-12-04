package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.LOGIN_200_JSON
import io.github.jay41chen.danmaku.data.remote.createAuthApi
import io.github.jay41chen.danmaku.data.remote.createTokenApi
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

// 真的 Retrofit + MockWebServer 模擬 server，token 存放用 InMemoryTokenLocalDataSource 當 fake（不碰磁碟）
class AuthRepositoryImplTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryTokenLocalDataSource
    private lateinit var repo: AuthRepositoryImpl
    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryTokenLocalDataSource()
        repo = AuthRepositoryImpl(
            createAuthApi(server.url("/")),
            localSource,
            fixedClock,
            TokenSessionManager(
                createTokenApi(server.url("/")),
                localSource,
                fixedClock,
            ),
        )
    }

    @After
    fun tearDown() {
        // g 測試會先手動 close，這裡重複 close 要保證不丟例外
        runCatching { server.close() }
    }

    // 組出 server 的錯誤 response body，省得重打 JSON
    private fun errorBody(code: String): String =
        """{"error":{"code":"$code","message":"x"}}"""

    // login 200 但存 token 時磁碟寫入失敗（IOException）：不 throw，回 LoginResult.NetworkError
    @Test
    fun login_200ButSaveThrowsIOException_returnsNetworkError() = runTest {
        val failingSource = object : TokenLocalDataSource by InMemoryTokenLocalDataSource() {
            override suspend fun save(token: AuthToken) {
                throw IOException("disk full")
            }
        }
        val failingRepo = AuthRepositoryImpl(
            createAuthApi(server.url("/")),
            failingSource,
            fixedClock,
            TokenSessionManager(createTokenApi(server.url("/")), failingSource, fixedClock),
        )
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        val result = failingRepo.login("jay", "pw")

        assertEquals(LoginResult.NetworkError, result)
    }

    // 驗證 200 時回傳 Success(user)，且 token 有存進 localSource
    @Test
    fun login_200_returnsSuccessAndSavesToken() = runTest {
        // step1：enqueue 200 + LOGIN_200_JSON
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 Success(User(1, "Jay"))
        assertEquals(LoginResult.Success(User(1, "Jay")), result)
        // step4：assert localSource.get() 存到的 token
        val saved = localSource.get()
        assertNotNull(saved)
        assertEquals("access-abc", saved!!.accessToken)
        assertEquals("refresh-xyz", saved.refreshToken)
        assertEquals(fixedClock.millis() + 900_000L, saved.expiresAtMillis)
    }

    // 驗證 400 + invalid_credentials 轉成 InvalidCredentials
    @Test
    fun login_400InvalidCredentials_returnsInvalidCredentials() = runTest {
        // step1：enqueue 400 + errorBody("invalid_credentials")
        server.enqueue(
            MockResponse.Builder().code(400).body(errorBody("invalid_credentials")).build()
        )
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 InvalidCredentials
        assertEquals(LoginResult.InvalidCredentials, result)
    }

    // 驗證 429 + Retry-After header 轉成 RateLimited(秒數)
    @Test
    fun login_429_returnsRateLimitedWithRetryAfter() = runTest {
        // step1：enqueue 429 + addHeader("Retry-After", "30") + errorBody("rate_limited")
        server.enqueue(
            MockResponse.Builder().code(429).addHeader("Retry-After", "30")
                .body(errorBody("rate_limited")).build()
        )
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 RateLimited(30)
        assertEquals(LoginResult.RateLimited(30), result)
    }

    // 驗證 503 轉成 Unavailable
    @Test
    fun login_503_returnsUnavailable() = runTest {
        // step1：enqueue 503 + errorBody("auth_unavailable")
        server.enqueue(MockResponse.Builder().code(503).body(errorBody("auth_unavailable")).build())
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 Unavailable
        assertEquals(LoginResult.Unavailable, result)
    }

    // 驗證 500 時帶出 server 的 error.code
    @Test
    fun login_500_returnsOtherWithServerCode() = runTest {
        // step1：enqueue 500 + errorBody("internal_error")
        server.enqueue(MockResponse.Builder().code(500).body(errorBody("internal_error")).build())
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 Other("internal_error")
        assertEquals(LoginResult.Other("internal_error"), result)
    }

    // 驗證 200 但 body 缺必要欄位時回 Other(null)，且不會存半套 token
    @Test
    fun login_200MalformedBody_returnsOther() = runTest {
        // step1：enqueue 200 + body {"access_token":"a"}
        server.enqueue(MockResponse.Builder().code(200).body("""{"access_token":"a"}""").build())
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 Other(null)
        assertEquals(LoginResult.Other(null), result)
        // step4：assert localSource.get() 還是 null（沒存到半套 token）
        assertNull(localSource.get())
    }

    // 驗證 server 連不上時回 NetworkError
    @Test
    fun login_serverDown_returnsNetworkError() = runTest {
        // step1：server.close()，讓連線被拒
        server.close()
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 NetworkError
        assertEquals(LoginResult.NetworkError, result)
    }

    // 驗證 proxy（例如 Render 冷啟動）回 502 + HTML 時，body 解析不了 → Other(null)，不會 crash
    @Test
    fun login_502HtmlBody_returnsOtherWithoutCode() = runTest {
        // step1：enqueue 502 + HTML body + Content-Type: text/html
        server.enqueue(
            MockResponse.Builder().code(502).addHeader("Content-Type", "text/html")
                .body("<html><body>Bad Gateway</body></html>").build()
        )
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 Other(null)
        assertEquals(LoginResult.Other(null), result)
    }

    // Retry-After 缺少時保守用 1 秒
    @Test
    fun login_429WithoutRetryAfter_defaultsToOneSecond() = runTest {
        // step1：enqueue 429 + errorBody("rate_limited")，不加 Retry-After header
        server.enqueue(MockResponse.Builder().code(429).body(errorBody("rate_limited")).build())
        // step2：repo.login(...)
        val result = repo.login("jay", "pw")
        // step3：assert 結果是 RateLimited(1)
        assertEquals(LoginResult.RateLimited(1), result)
    }

    // login 不該收到 401（帳密錯誤是 400），萬一收到當成 Other(null)
    @Test
    fun login_401_returnsOtherWithoutCode() = runTest {
        server.enqueue(MockResponse.Builder().code(401).build())
        assertEquals(LoginResult.Other(null), repo.login("jay", "pw"))
    }

    @Test
    fun me_200_returnsSuccessWithUser() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"id":7,"username":"jay"}""").build())
        val result = repo.me()
        assertEquals(ApiResult.Success(User(7, "jay")), result)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/me", request.target)
    }

    // 不用 retrofit2.HttpException 就接不到 401，這題同時守住 import 沒選錯
    @Test
    fun me_401_returnsUnauthorized() = runTest {
        server.enqueue(MockResponse.Builder().code(401).build())
        assertEquals(ApiResult.Failure(ApiError.Unauthorized), repo.me())
    }

    @Test
    fun me_503_returnsUnavailable() = runTest {
        server.enqueue(MockResponse.Builder().code(503).body(errorBody("auth_unavailable")).build())
        assertEquals(ApiResult.Failure(ApiError.Unavailable), repo.me())
    }

    @Test
    fun me_429_returnsRateLimitedWithRetryAfter() = runTest {
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "12").build())
        assertEquals(ApiResult.Failure(ApiError.RateLimited(12)), repo.me())
    }

    @Test
    fun me_429WithoutRetryAfter_defaultsToOneSecond() = runTest {
        server.enqueue(MockResponse.Builder().code(429).build())
        assertEquals(ApiResult.Failure(ApiError.RateLimited(1)), repo.me())
    }

    @Test
    fun me_500_returnsOtherWithServerCode() = runTest {
        server.enqueue(MockResponse.Builder().code(500).body(errorBody("internal_error")).build())
        assertEquals(ApiResult.Failure(ApiError.Other("internal_error")), repo.me())
    }

    @Test
    fun me_502HtmlBody_returnsOtherWithoutCode() = runTest {
        server.enqueue(
            MockResponse.Builder().code(502).addHeader("Content-Type", "text/html")
                .body("<html><body>Bad Gateway</body></html>").build()
        )
        assertEquals(ApiResult.Failure(ApiError.Other(null)), repo.me())
    }

    @Test
    fun me_serverDown_returnsNetworkError() = runTest {
        server.close()
        assertEquals(ApiResult.Failure(ApiError.NetworkError), repo.me())
    }

    @Test
    fun me_200MalformedBody_returnsOtherWithoutCode() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"id":"x"}""").build())
        assertEquals(ApiResult.Failure(ApiError.Other(null)), repo.me())
    }

    // 驗證 logout 有委派給 sessionManager：本機清掉且 /logout request 送出
    @Test
    fun logout_withStoredToken_clearsLocalAndSendsLogoutRequest() = runTest {
        localSource.save(AuthToken("a", "r", 0L))
        server.enqueue(MockResponse.Builder().code(204).build())
        repo.logout()
        assertNull(localSource.get())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/logout", request.url.encodedPath)
    }

    // 沒有 token 時 isLoggedIn 是 false
    @Test
    fun isLoggedIn_noToken_isFalse() = runTest {
        assertFalse(repo.isLoggedIn.first())
    }

    // 存了 token 變 true，清掉後回到 false
    @Test
    fun isLoggedIn_followsSaveAndClear() = runTest {
        localSource.save(AuthToken("a", "r", 0L))
        assertTrue(repo.isLoggedIn.first())
        localSource.clear()
        assertFalse(repo.isLoggedIn.first())
    }
}
