package io.github.jay41chen.danmaku.data.remote

import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.github.jay41chen.danmaku.data.remote.dto.toRoom
import io.github.jay41chen.danmaku.domain.model.ApiErrorException
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.serialization.json.Json

/**
 * 房間列表的分頁來源：key 是 server 給的 page token（cursor），第一頁沒有 token（null）。
 * 每次 refresh 或資料失效，Pager 會建立新的實例。
 */
internal class RoomPagingSource(
    private val api: RoomApi,
    private val errorJson: Json,
) : PagingSource<String, Room>() {

    override suspend fun load(params: LoadParams<String>): LoadResult<String, Room> {
        val pageToken = params.key
        val size = params.loadSize
        val result = safeApiCall(errorJson) { api.listRooms(limit = size, pageToken = pageToken) }
        return when (result) {
            is ApiResult.Failure -> LoadResult.Error(
                throwable = ApiErrorException(result.error)
            )

            is ApiResult.Success -> {
                val nextKey = result.value.nextPageToken
                val rooms = result.value.rooms.mapIndexed { _, dto -> dto.toRoom() }
                LoadResult.Page(
                    prevKey = null,
                    nextKey = nextKey,
                    data = rooms,
                )
            }
        }
    }

    override fun getRefreshKey(state: PagingState<String, Room>): String? {
        return null
    }
}
