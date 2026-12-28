package io.github.jay41chen.danmaku.data.remote.adapter

import retrofit2.Response
import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.Converter
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import java.io.IOException
import java.lang.reflect.Type
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class SomeDto(val name: String)

// 測試專用 API：ApiResult 回傳型別、Unit、以及不是 ApiResult 的一般回傳型別
private interface ResultTestApi {
    @GET("get")
    suspend fun get(): ApiResult<SomeDto>

    @GET("empty")
    suspend fun empty(): ApiResult<Unit>

    @GET("with-response")
    suspend fun withResponse(): ApiResult<Response<SomeDto>>

    @GET("plain")
    suspend fun plain(): SomeDto
}

private fun createResultTestApi(baseUrl: HttpUrl): ResultTestApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(ResultTestApi::class.java)

class ApiResultCallTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ResultTestApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createResultTestApi(server.url("/"))
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun json(code: Int, body: String) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    // 200 + 正常 JSON → Success(dto)
    @Test
    fun get_200_returnsSuccess() = runTest {
        server.enqueue(json(200, """{"name":"a"}"""))

        assertEquals(ApiResult.Success(SomeDto("a")), api.get())
    }

    // 401 → Failure(Unauthorized)
    @Test
    fun get_401_returnsUnauthorized() = runTest {
        server.enqueue(MockResponse.Builder().code(401).build())

        assertEquals(ApiResult.Failure(ApiError.Unauthorized), api.get())
    }

    // 429 + Retry-After: 30 → Failure(RateLimited(30))
    @Test
    fun get_429_returnsRateLimitedWithRetryAfter() = runTest {
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "30").build())

        assertEquals(ApiResult.Failure(ApiError.RateLimited(30)), api.get())
    }

    private fun rateLimitedResponse(body: String) =
        MockResponse.Builder().code(429).addHeader("Retry-After", "30")
            .addHeader("Content-Type", "application/json").body(body).build()

    // 429 captcha_required + site key → Failure(CaptchaRequired)
    @Test
    fun get_429CaptchaRequired_returnsCaptchaRequiredWithSiteKey() = runTest {
        server.enqueue(
            rateLimitedResponse(
                """{"error":{"code":"captcha_required","message":"captcha required","captcha_site_key":"k1"}}"""
            )
        )

        assertEquals(ApiResult.Failure(ApiError.CaptchaRequired("k1")), api.get())
    }

    // 其他 429 一律照舊是 RateLimited：沒有 key、空 key、一般 code、壞掉的 body、空 body
    @Test
    fun get_429WithoutUsableCaptchaChallenge_returnsRateLimited() = runTest {
        listOf(
            """{"error":{"code":"captcha_required","message":"x"}}""",
            """{"error":{"code":"captcha_required","message":"x","captcha_site_key":""}}""",
            """{"error":{"code":"captcha_required","message":"x","captcha_site_key":null}}""",
            """{"error":{"code":"rate_limited","message":"x"}}""",
            """{"error":{"code":"rate_limited","message":"x","captcha_site_key":"k1"}}""",
            """{"error":""",
            "<html></html>",
            "",
        ).forEach { body ->
            server.enqueue(rateLimitedResponse(body))

            assertEquals(body, ApiResult.Failure(ApiError.RateLimited(30)), api.get())
        }
    }

    // 429 的 body 讀取失敗（IOException）→ 還是 RateLimited
    @Test
    fun toApiError_429UnreadableBody_returnsRateLimited() {
        val response = Response.error<SomeDto>(429, "x".toResponseBody("application/json".toMediaType()))
        val unreadable = Converter<ResponseBody, ErrorResponse> { throw IOException("boom") }

        assertEquals(ApiError.RateLimited(1), response.toApiError(unreadable))
    }

    // 503 → Failure(Unavailable)
    @Test
    fun get_503_returnsUnavailable() = runTest {
        server.enqueue(MockResponse.Builder().code(503).build())

        assertEquals(ApiResult.Failure(ApiError.Unavailable), api.get())
    }

    // 400 + error JSON → Failure(Other(code))，code 取自 server 回的 error.code
    @Test
    fun get_400WithErrorBody_returnsOtherWithCode() = runTest {
        server.enqueue(json(400, """{"error":{"code":"xxx","message":"bad"}}"""))

        assertEquals(ApiResult.Failure(ApiError.Other("xxx")), api.get())
    }

    // 連不上 server → Failure(NetworkError)
    @Test
    fun get_serverDown_returnsNetworkError() = runTest {
        server.close()

        assertEquals(ApiResult.Failure(ApiError.NetworkError), api.get())
    }

    // 200 + 壞掉的 JSON → Failure(Other(null))，不丟例外
    @Test
    fun get_200MalformedJson_returnsOtherWithoutCode() = runTest {
        server.enqueue(json(200, """{"name":"""))

        assertEquals(ApiResult.Failure(ApiError.Other(null)), api.get())
    }

    // 204 + ApiResult<Unit> → Success(Unit)
    @Test
    fun empty_204_returnsSuccessUnit() = runTest {
        server.enqueue(MockResponse.Builder().code(204).build())

        assertEquals(ApiResult.Success(Unit), api.empty())
    }

    // 204 + ApiResult<SomeDto>（2xx 但沒有 body 且不是 Unit）→ Failure(Other(null))
    @Test
    fun get_204_returnsOtherWithoutCode() = runTest {
        server.enqueue(MockResponse.Builder().code(204).build())

        assertEquals(ApiResult.Failure(ApiError.Other(null)), api.get())
    }

    // 呼叫端取消時 await 丟 CancellationException，api.get() 從未正常回傳（取消沒被吞成 Failure）；server 延遲回應，確認 request 已送出才取消
    @Test
    fun get_cancelled_throwsCancellationException() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200).body("""{"name":"a"}""")
                .headersDelay(10, TimeUnit.SECONDS).build()
        )

        var returned: ApiResult<SomeDto>? = null
        val deferred = async(Dispatchers.IO) { returned = api.get() }
        withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
        deferred.cancel()

        try {
            deferred.await()
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            assertTrue(deferred.isCancelled)
            assertNull(returned)
        }
    }

    // 非 2xx 時 errorConverter 丟出非 Serialization/IO 的例外：要回 Failure(Other(null))，不能讓呼叫卡死；用真實時間 timeout 保護
    @Test
    fun get_errorConverterThrows_returnsOtherWithoutHanging() = runTest {
        val throwingFactory = object : Converter.Factory() {
            override fun responseBodyConverter(
                type: Type,
                annotations: Array<out Annotation>,
                retrofit: Retrofit,
            ): Converter<ResponseBody, *>? {
                if (type != ErrorResponse::class.java) return null
                return Converter<ResponseBody, ErrorResponse> { throw IllegalStateException("boom") }
            }
        }
        val brokenApi = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(throwingFactory)
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .addCallAdapterFactory(ApiResultCallAdapterFactory())
            .build()
            .create(ResultTestApi::class.java)
        server.enqueue(json(400, """{"error":{"code":"xxx","message":"bad"}}"""))

        val result = withContext(Dispatchers.IO) { withTimeout(5.seconds) { brokenApi.get() } }

        assertEquals(ApiResult.Failure(ApiError.Other(null)), result)
    }

    // 回傳型別不是 ApiResult 時 factory 不接手，走預設 adapter，照原本行為回裸 DTO
    @Test
    fun plain_200_returnsBareDto() = runTest {
        server.enqueue(json(200, """{"name":"p"}"""))

        assertEquals(SomeDto("p"), api.plain())
    }

    // ApiResult<Response<T>>：body 照樣解析成 T，header 讀得到
    @Test
    fun withResponse_200_keepsHeaderAndBody() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Has-More", "true").body("""{"name":"a"}""").build()
        )

        val response = (api.withResponse() as ApiResult.Success).value

        assertEquals(SomeDto("a"), response.body())
        assertEquals("true", response.headers()["Has-More"])
    }

    @Test
    fun withResponse_missingHeader_isNull() = runTest {
        server.enqueue(json(200, """{"name":"a"}"""))

        val response = (api.withResponse() as ApiResult.Success).value

        assertNull(response.headers()["Has-More"])
    }

    @Test
    fun withResponse_4xx_isFailure() = runTest {
        server.enqueue(json(404, """{"error":{"code":"room_not_found","message":"no"}}"""))

        assertEquals(ApiResult.Failure(ApiError.Other("room_not_found")), api.withResponse())
    }

    @Test
    fun withResponse_204_isOtherFailure() = runTest {
        server.enqueue(MockResponse.Builder().code(204).build())

        assertEquals(ApiResult.Failure(ApiError.Other(null)), api.withResponse())
    }
}
