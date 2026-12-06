package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.CreateRoomRequest
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomDetailDto
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomListPagingDataSourceTest {

    // 這些測試不會呼叫 load，所以 API 全部不會被用到
    private object UnusedApi : RoomApi {
        override suspend fun listRooms(limit: Int, pageToken: String?): ApiResult<RoomListResponse> =
            error("not used")

        override suspend fun listPopularRooms(sort: String, limit: Int): ApiResult<PopularRoomListResponse> =
            error("not used")

        override suspend fun getRoom(publicId: String): ApiResult<RoomDetailDto> = error("not used")

        override suspend fun createRoom(body: CreateRoomRequest): ApiResult<RoomDetailDto> = error("not used")
    }

    private fun dataSource() = RoomListPagingDataSource(UnusedApi)

    // factory 產生的是 RoomPagingSource，而且剛產生時還有效
    @Test
    fun pagingSourceFactory_producesRoomPagingSource() {
        val source = dataSource().pagingSourceFactory()()

        assertTrue(source is RoomPagingSource)
        assertFalse(source.invalid)
    }

    // invalidate() 會讓之前產生的所有 source 失效
    @Test
    fun invalidate_invalidatesPreviouslyProducedSources() {
        val ds = dataSource()
        val factory = ds.pagingSourceFactory()
        val a = factory()
        val b = factory()

        ds.invalidate()

        assertTrue(a.invalid)
        assertTrue(b.invalid)
    }

    // 這條守住「每次回傳同一個 factory」：兩次分開呼叫 pagingSourceFactory() 產生的 source 都收得到 invalidate
    @Test
    fun invalidate_reachesSourcesFromSeparateFactoryCalls() {
        val ds = dataSource()
        val a = ds.pagingSourceFactory()()
        val b = ds.pagingSourceFactory()()

        ds.invalidate()

        assertTrue(a.invalid)
        assertTrue(b.invalid)
    }

    // invalidate 之後新產生的 source 是新的實例，而且有效
    @Test
    fun sourcesProducedAfterInvalidate_areFreshAndValid() {
        val ds = dataSource()
        val s1 = ds.pagingSourceFactory()()

        ds.invalidate()
        val s2 = ds.pagingSourceFactory()()

        assertNotSame(s1, s2)
        assertFalse(s2.invalid)
    }
}
