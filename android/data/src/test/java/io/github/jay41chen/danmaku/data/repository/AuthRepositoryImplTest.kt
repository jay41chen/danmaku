package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.data.local.summary
import io.github.jay41chen.danmaku.data.remote.LOGIN_200_JSON
import io.github.jay41chen.danmaku.data.remote.createAuthApi
import io.github.jay41chen.danmaku.data.remote.createTokenApi
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

// 真的 Retrofit + MockWebServer 模擬 server，token 存放用 InMemoryAccountLocalDataSource 當 fake（不碰磁碟）
class AuthRepositoryImplTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryAccountLocalDataSource
    private lateinit var sessionManager: TokenSessionManager
    private lateinit var repo: AuthRepositoryImpl
    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryAccountLocalDataSource()
        sessionManager = TokenSessionManager(
            createTokenApi(server.url("/")),
            localSource,
            fixedClock,
        )
        repo = AuthRepositoryImpl(
            createAuthApi(server.url("/")),
            localSource,
            fixedClock,
            sessionManager,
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
        val saved = localSource.current()
        assertNotNull(saved)
        assertEquals(1L, saved!!.user.id)
        assertEquals("Jay", saved.user.username)
        assertEquals("access-abc", saved.token.accessToken)
        assertEquals("refresh-xyz", saved.token.refreshToken)
        assertEquals(fixedClock.millis() + 900_000L, saved.token.expiresAtMillis)
    }

    // 已經有別的帳號，新登入的放到最前面（成為目前使用中），舊的留在後面
    @Test
    fun login_200_withExistingAccount_newAccountBecomesCurrent() = runTest {
        localSource.set(account(7, "b-access", "b-refresh"))
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        repo.login("jay", "pw")

        assertEquals(listOf("1:access-abc", "7:b-access"), localSource.snapshot.summary())
    }

    // 同一個人再登入：取代舊的項目，不會有兩個
    @Test
    fun login_200_sameUserAgain_replacesOldEntry() = runTest {
        localSource.set(account(1, "stale-access", "stale-refresh"), account(7, "b-access", "b-refresh"))
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        repo.login("jay", "pw")

        assertEquals(listOf("1:access-abc", "7:b-access"), localSource.snapshot.summary())
    }

    // 讓 A（id 1，LOGIN_200_JSON 登入的就是它）過期：清單只有 A，refresh 被拒絕
    private suspend fun expireAccountA() {
        localSource.set(account(1, "a-access", "a-refresh"))
        server.enqueue(MockResponse.Builder().code(401).build())
        sessionManager.refresh(1, "a-access")
    }

    // 登入的就是有過期提示的帳號：提示清掉
    @Test
    fun login_200_clearsExpiredLoginOfSameUser() = runTest {
        expireAccountA()
        assertEquals(ExpiredLogin(1, "user1"), repo.expiredLogin.value)
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        repo.login("jay", "pw")

        assertNull(repo.expiredLogin.value)
    }

    // 登入的是別人：提示留著
    @Test
    fun login_200_keepsExpiredLoginOfOtherUser() = runTest {
        localSource.set(account(7, "b-access", "b-refresh"))
        server.enqueue(MockResponse.Builder().code(401).build())
        sessionManager.refresh(7, "b-access")
        assertEquals(ExpiredLogin(7, "user7"), repo.expiredLogin.value)
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        repo.login("jay", "pw")

        assertEquals(ExpiredLogin(7, "user7"), repo.expiredLogin.value)
    }

    // repo.dismissExpiredLogin 委派給 sessionManager
    @Test
    fun dismissExpiredLogin_delegatesToSessionManager() = runTest {
        expireAccountA()

        repo.dismissExpiredLogin(1)

        assertNull(sessionManager.expiredLogin.value)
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

    // 429 captcha_required → LoginResult.CaptchaRequired；重送時 token 進到 request body
    @Test
    fun login_429CaptchaRequired_thenResendWithToken() = runTest {
        server.enqueue(
            MockResponse.Builder().code(429).addHeader("Retry-After", "30").body(
                """{"error":{"code":"captcha_required","message":"captcha required","captcha_site_key":"k1"}}"""
            ).build()
        )
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        assertEquals(LoginResult.CaptchaRequired("k1"), repo.login("jay", "pw"))
        assertEquals(LoginResult.Success(User(1, "Jay")), repo.login("jay", "pw", "tok"))

        assertEquals("""{"username":"jay","password":"pw"}""", server.takeRequest().body?.utf8())
        assertEquals(
            """{"username":"jay","password":"pw","captcha_token":"tok"}""",
            server.takeRequest().body?.utf8(),
        )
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
        assertNull(localSource.current())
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

    // 驗證 logout 有委派給 sessionManager：本機清掉且 /logout request 送出
    @Test
    fun logout_withStoredToken_clearsLocalAndSendsLogoutRequest() = runTest {
        localSource.set(account(1, "a", "r"))
        server.enqueue(MockResponse.Builder().code(204).build())
        repo.logout()
        assertNull(localSource.current())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/logout", request.url.encodedPath)
    }

    @Test
    fun switchAccount_movesThatAccountToFront() = runTest {
        localSource.set(account(1), account(2), account(3))
        repo.switchAccount(3)
        assertEquals(listOf("3:a3", "1:a1", "2:a2"), localSource.snapshot.summary())
    }
}
