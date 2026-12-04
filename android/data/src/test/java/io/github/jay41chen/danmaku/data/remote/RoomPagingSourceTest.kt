package io.github.jay41chen.danmaku.data.remote

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiErrorException
import io.github.jay41chen.danmaku.domain.model.Room
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Before
import org.junit.Test

class RoomPagingSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: RoomPagingSource

    private val pageBody =
        """{"rooms":[{"public_id":"p1","room_name":"Room One"},{"public_id":"p2","room_name":"Room Two"}],"next_page_token":"tok-2"}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        source = RoomPagingSource(
            api = createRoomApi(server.url("/")),
            errorJson = Json { ignoreUnknownKeys = true },
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun refresh(size: Int = 20) =
        LoadParams.Refresh<String>(key = null, loadSize = size, placeholdersEnabled = false)

    private fun append(key: String, size: Int = 20) =
        LoadParams.Append(key = key, loadSize = size, placeholdersEnabled = false)

    // 驗證第一頁：request 帶 limit 且沒有 page_token，結果的 data 正確對應、prevKey 為 null、nextKey 取自 body
    @Test
    fun refresh_firstPage_mapsRoomsAndNextKey() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(pageBody).build())

        val result = source.load(refresh(size = 30))

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/rooms?limit=30", request.target)
        assertTrue(result is LoadResult.Page)
        result as LoadResult.Page
        assertEquals(
            listOf(Room(publicId = "p1", name = "Room One"), Room(publicId = "p2", name = "Room Two")),
            result.data,
        )
        assertNull(result.prevKey)
        assertEquals("tok-2", result.nextKey)
    }

    // 驗證 append：key 會被帶成 page_token query 參數
    @Test
    fun append_sendsPageToken() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(pageBody).build())

        source.load(append(key = "tok"))

        val request = server.takeRequest()
        assertEquals("/rooms?limit=20&page_token=tok", request.target)
    }

    // 驗證最後一頁：body 沒有 next_page_token → nextKey 為 null
    @Test
    fun lastPage_withoutNextToken_nextKeyIsNull() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200)
                .body("""{"rooms":[{"public_id":"p9","room_name":"Last"}]}""").build()
        )

        val result = source.load(append(key = "tok"))

        assertTrue(result is LoadResult.Page)
        result as LoadResult.Page
        assertNull(result.nextKey)
        assertEquals(1, result.data.size)
    }

    // 驗證 503 → LoadResult.Error，throwable 是帶 ApiError.Unavailable 的 ApiErrorException
    @Test
    fun http503_returnsErrorUnavailable() = runTest {
        server.enqueue(MockResponse.Builder().code(503).build())

        assertApiError(ApiError.Unavailable, source.load(refresh()))
    }

    // 驗證 401 → LoadResult.Error，帶 ApiError.Unauthorized
    @Test
    fun http401_returnsErrorUnauthorized() = runTest {
        server.enqueue(MockResponse.Builder().code(401).build())

        assertApiError(ApiError.Unauthorized, source.load(refresh()))
    }

    // 驗證連線中斷（IOException）→ LoadResult.Error，帶 ApiError.NetworkError
    @Test
    fun networkFailure_returnsErrorNetworkError() = runTest {
        server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())

        assertApiError(ApiError.NetworkError, source.load(refresh()))
    }

    // 驗證 200 但 body 格式壞掉（SerializationException）→ LoadResult.Error，帶 ApiError.Other(null)，不會往外丟例外
    @Test
    fun malformedBody_returnsErrorOther() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"rooms":"x"}""").build())

        assertApiError(ApiError.Other(code = null), source.load(refresh()))
    }

    // 驗證 getRefreshKey 永遠回 null（refresh 一律從第一頁開始）
    @Test
    fun getRefreshKey_returnsNull() {
        val state = PagingState(
            pages = listOf(
                LoadResult.Page(
                    data = listOf(Room(publicId = "p1", name = "Room One")),
                    prevKey = null,
                    nextKey = "tok-2",
                )
            ),
            anchorPosition = 0,
            config = PagingConfig(20),
            leadingPlaceholderCount = 0,
        )

        assertNull(source.getRefreshKey(state))
    }

    private fun assertApiError(expected: ApiError, result: LoadResult<String, Room>) {
        assertTrue(result is LoadResult.Error)
        val throwable = (result as LoadResult.Error).throwable
        assertTrue(throwable is ApiErrorException)
        assertEquals(expected, (throwable as ApiErrorException).error)
    }
}
