package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST

// 實驗用 API：一個走 converter 序列化，一個直接送 raw RequestBody
private interface ExperimentApi {
    @POST("json")
    suspend fun sendJson(@Body body: LoginRequest): ResponseBody

    @POST("raw")
    suspend fun sendRaw(@Body body: RequestBody): ResponseBody
}

// 與 createAuthApi 相同的 Retrofit 設定，只是換成 ExperimentApi
private fun createExperimentApi(baseUrl: HttpUrl): ExperimentApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(ExperimentApi::class.java)

// 實驗：converter 的 media type 只套用在它自己序列化的 body，不影響 raw RequestBody / ResponseBody
class ConverterContentTypeTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ExperimentApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createExperimentApi(server.url("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    // converter 序列化的 body 會帶 converter 的 media type（可能附 charset，所以用 startsWith）
    @Test
    fun jsonBody_getsConverterMediaType() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("ok").build())
        api.sendJson(LoginRequest("jay", "pw"))

        val contentType = server.takeRequest().headers["Content-Type"]
        println("OBSERVED jsonBody Content-Type = $contentType")
        assertNotNull(contentType)
        assertTrue(contentType!!.startsWith("application/json"))
    }

    // 直接傳 RequestBody 時 converter 不介入，保留自己的 media type
    @Test
    fun rawRequestBody_keepsItsOwnMediaType() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("ok").build())
        api.sendRaw("hello".toRequestBody("text/plain".toMediaType()))

        val request = server.takeRequest()
        val contentType = request.headers["Content-Type"]
        println("OBSERVED rawRequestBody Content-Type = $contentType")
        assertNotNull(contentType)
        assertTrue(contentType!!.startsWith("text/plain"))
        assertEquals("hello", request.body?.utf8())
    }

    // 回傳型別是 ResponseBody 時不會被當 JSON 解析，HTML 原樣拿到、不丟例外
    @Test
    fun responseBody_isNotParsedAsJson() = runTest {
        val html = "<html>Bad Gateway</html>"
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/html").body(html).build(),
        )
        val res = api.sendJson(LoginRequest("jay", "pw"))

        println("OBSERVED responseBody response Content-Type = ${res.contentType()}")
        assertEquals(html, res.string())
        println("OBSERVED responseBody request Content-Type = ${server.takeRequest().headers["Content-Type"]}")
    }
}
