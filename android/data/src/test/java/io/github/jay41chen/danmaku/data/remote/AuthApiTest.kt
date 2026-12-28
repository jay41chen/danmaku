package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.domain.model.ApiResult
import junit.framework.TestCase.assertEquals
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

// MockWebServer = Go httptest.NewServer 的反向：假 server、真 client
class AuthApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: AuthApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createAuthApi(server.url("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    // 驗證 login 收到 200 時，response 能正確解析成 LoginResponse，且 request 的 method / path / body 正確
    @Test
    fun login_200_parsesResponse() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())
        val res = (api.login(LoginRequest(username = "aaa", password = "bbb")) as ApiResult.Success).value
        assertEquals("access-abc", res.accessToken)
        assertEquals("refresh-xyz", res.refreshToken)
        assertEquals(900L, res.expiresIn)        // expiresIn 是 Long，所以預期值要寫 900L
        assertEquals(1L, res.user.id)
        assertEquals("Jay", res.user.username)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/login", request.target)
        assertEquals("""{"username":"aaa","password":"bbb"}""", request.body?.utf8())
    }

    // captcha_token 有值才出現在 JSON（沒有值時不送，見 login_200_parsesResponse 的完整 body 斷言）
    @Test
    fun login_withCaptchaToken_sendsItAsCaptchaToken() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(LOGIN_200_JSON).build())

        api.login(LoginRequest(username = "aaa", password = "bbb", captchaToken = "tok"))

        assertEquals(
            """{"username":"aaa","password":"bbb","captcha_token":"tok"}""",
            server.takeRequest().body?.utf8(),
        )
    }
}
