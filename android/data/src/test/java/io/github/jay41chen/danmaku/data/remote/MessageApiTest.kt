package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.domain.model.ApiResult
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test

class MessageApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: MessageApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createMessageApi(server.url("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    // send 把 idempotencyKey 放在 Idempotency-Key header，body 與 path 不變
    @Test
    fun send_putsKeyInIdempotencyKeyHeader() = runTest {
        server.enqueue(MockResponse.Builder().code(201).body("""{"id":1,"content":"hi"}""").build())

        api.send("abc", SendMessageRequest("hi"), "key-123", AccountTag(7))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/rooms/abc/messages", request.target)
        assertEquals("key-123", request.headers["Idempotency-Key"])
        assertEquals("""{"content":"hi"}""", request.body?.utf8())
    }

    // @Tag 的 AccountTag 會原樣掛在 OkHttp request 上，AccessTokenInterceptor 才讀得到
    @Test
    fun send_attachesAccountTagToOkHttpRequest() = runTest {
        server.enqueue(MockResponse.Builder().code(201).body("""{"id":1,"content":"hi"}""").build())
        var seen: AccountTag? = null
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                seen = chain.request().tag(AccountTag::class.java)
                chain.proceed(chain.request())
            }
            .build()
        val taggedApi = createMessageApi(server.url("/"), client)

        taggedApi.send("abc", SendMessageRequest("hi"), "key-123", AccountTag(42))

        assertEquals(42L, seen?.userId)
    }

    // 201 body 帶 idempotency_key：解進 DTO
    @Test
    fun send_responseWithIdempotencyKey_isParsed() = runTest {
        server.enqueue(
            MockResponse.Builder().code(201)
                .body("""{"id":5,"user_id":7,"username":"jay","content":"hi","idempotency_key":"key-123"}""")
                .build(),
        )

        val result = api.send("abc", SendMessageRequest("hi"), "key-123", AccountTag(7))

        val dto = (result as ApiResult.Success).value
        assertEquals("key-123", dto.idempotencyKey)
    }

    // 沒有 idempotency_key 欄位（歷史 GET）：null
    @Test
    fun history_withoutIdempotencyKey_isNull() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""[{"id":5,"content":"hi"}]""").build())

        val result = api.history("abc", null)

        val dto: MessageDto = (result as ApiResult.Success).value.body()!!.single()
        assertNull(dto.idempotencyKey)
    }

    // beforeId 放在 ?before=；Has-More header 讀得到
    @Test
    fun history_withBeforeId_addsQueryAndKeepsHeader() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Has-More", "false").body("[]").build())

        val result = api.history("abc", 901)

        assertEquals("/rooms/abc/messages?before=901", server.takeRequest().target)
        assertEquals("false", (result as ApiResult.Success).value.headers()["Has-More"])
    }

    @Test
    fun history_withoutBeforeId_noQuery() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("[]").build())

        api.history("abc", null)

        assertEquals("/rooms/abc/messages", server.takeRequest().target)
    }
}
