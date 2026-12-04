package io.github.jay41chen.danmaku.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.RoomPagingSource
import io.github.jay41chen.danmaku.data.remote.dto.toPopularRoom
import io.github.jay41chen.danmaku.data.remote.safeApiCall
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

private const val PAGE_SIZE = 20
private const val POPULAR_SORT = "viewers"

// 跟 web 一樣
private const val POPULAR_LIMIT = 10
private val POPULAR_REFRESH_INTERVAL = 30.seconds

internal class RoomRepositoryImpl @Inject constructor(
    private val remoteSource: RoomApi,
    private val errorJson: Json,
) : RoomRepository {

    override fun rooms(): Flow<PagingData<Room>> {
        val pagingConfig = PagingConfig(pageSize = PAGE_SIZE)
        val pager = Pager(
            config = pagingConfig,
        ) {
            RoomPagingSource(
                api = remoteSource,
                errorJson = errorJson,
            )
        }
        return pager.flow
    }

    // 熱門房間的輪詢 Flow：訂閱就立刻抓一次，之後每 30 秒抓一次；collector 取消（例如 stateIn 停掉上游）時迴圈跟著停
    override fun popularRooms(): Flow<ApiResult<List<PopularRoom>>> {
        val flow = flow {
            while (true) {
                val popularRooms = safeApiCall(errorJson) {
                    remoteSource.listPopularRooms(
                        sort = POPULAR_SORT,
                        limit = POPULAR_LIMIT,
                    ).rooms.map { it.toPopularRoom() }
                }
                emit(popularRooms)
                delay(POPULAR_REFRESH_INTERVAL)
            }
        }
        return flow
    }
}
