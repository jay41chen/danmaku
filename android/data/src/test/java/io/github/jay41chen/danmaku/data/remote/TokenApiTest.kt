package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.domain.model.ApiResult
import junit.framework.TestCase.assertEquals
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class TokenApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: TokenApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createTokenApi(server.url("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    // 驗證 logout 收到 204 時回 Success(Unit)，且 request 的 method / path / body 正確
    @Test
    fun logout_204_sendsRefreshTokenBody() = runTest {
        server.enqueue(MockResponse.Builder().code(204).build())

        assertEquals(ApiResult.Success(Unit), api.logout(RefreshRequest("r1")))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/logout", request.target)
        assertEquals("""{"refresh_token":"r1"}""", request.body?.utf8())
    }
}
