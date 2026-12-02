package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// 真的 OkHttpClient + MockWebServer，檢查 server 實際收到的 Authorization header
class TokenInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var localSource: InMemoryTokenLocalDataSource
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        localSource = InMemoryTokenLocalDataSource()
        client = OkHttpClient.Builder().addInterceptor(TokenInterceptor(localSource)).build()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun call(builder: Request.Builder = Request.Builder()) {
        server.enqueue(MockResponse.Builder().code(200).build())
        client.newCall(builder.url(server.url("/me")).build()).execute().close()
    }

    private suspend fun saveToken() {
        localSource.save(AuthToken("access-abc", "refresh-xyz", 0L))
    }

    @Test
    fun withToken_addsBearerHeader() = runTest {
        saveToken()
        call()
        val values = server.takeRequest().headers.values("Authorization")
        assertEquals(listOf("Bearer access-abc"), values)
    }

    @Test
    fun withoutToken_noAuthorizationHeader() = runTest {
        call()
        assertEquals(emptyList<String>(), server.takeRequest().headers.values("Authorization"))
    }

    // header() 要取代而不是 addHeader() 附加，否則會送出兩個 Authorization
    @Test
    fun existingAuthorizationHeader_isReplacedNotAppended() = runTest {
        saveToken()
        call(Request.Builder().header("Authorization", "Bearer stale"))
        val values = server.takeRequest().headers.values("Authorization")
        assertEquals(listOf("Bearer access-abc"), values)
    }
}
