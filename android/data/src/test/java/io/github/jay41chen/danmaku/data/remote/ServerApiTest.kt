package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.domain.model.ApiResult
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class ServerApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ServerApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = createServerApi(server.url("/"))
    }

    @After
    fun tearDown() {
        server.close()
    }

    // server 醒著：204 No Content → Success(Unit)，且是 GET /ping
    @Test
    fun ping_204_isSuccess() = runTest {
        server.enqueue(MockResponse.Builder().code(204).build())

        assertEquals(ApiResult.Success(Unit), api.ping())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/ping", request.target)
    }

    // 主機的 proxy 在 instance 開機中會回 5xx → Failure（WakeGate 要繼續等）
    @Test
    fun ping_503_isFailure() = runTest {
        server.enqueue(MockResponse.Builder().code(503).build())

        assertTrue(api.ping() is ApiResult.Failure)
    }
}
