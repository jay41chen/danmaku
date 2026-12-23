package io.github.jay41chen.danmaku.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.RoomListPagingDataSource
import io.github.jay41chen.danmaku.data.remote.dto.CreateRoomRequest
import io.github.jay41chen.danmaku.data.remote.dto.toPopularRoom
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.map
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val PAGE_SIZE = 20
private const val POPULAR_SORT = "viewers"

// 跟 web 一樣
private const val POPULAR_LIMIT = 10
private val POPULAR_REFRESH_INTERVAL = 30.seconds

internal class RoomRepositoryImpl @Inject constructor(
    private val remoteSource: RoomApi,
    private val pagingDataSource: RoomListPagingDataSource,
    // 名字是 socket 的設定，這裡只用 rateLimitJitterMillis：跟抓歷史共用同一個值，test 也能換掉；為一個值另開型別不划算
    private val config: RealtimeConfig,
) : RoomRepository {

    // 房間列表的分頁 Flow，Home 的 ViewModel 訂閱；PagingSource 由 pagingDataSource 提供，建房成功後由 createRoom 呼叫 pagingDataSource.invalidate() 讓 Pager 重新載入
    override fun rooms(): Flow<PagingData<Room>> {
        val pagingConfig = PagingConfig(pageSize = PAGE_SIZE)
        val pager = Pager(
            config = pagingConfig,
            pagingSourceFactory = pagingDataSource.pagingSourceFactory(),
        )
        return pager.flow
    }

    // 熱門房間的輪詢 Flow：訂閱就立刻抓一次，之後每 30 秒抓一次；collector 取消（例如 stateIn 停掉上游）時迴圈跟著停
    override fun popularRooms(): Flow<ApiResult<List<PopularRoom>>> {
        val flow = flow {
            while (true) {
                val popularRooms = remoteSource.listPopularRooms(
                    sort = POPULAR_SORT,
                    limit = POPULAR_LIMIT,
                ).map { response -> response.rooms.map { it.toPopularRoom() } }
                emit(popularRooms)
                delay(POPULAR_REFRESH_INTERVAL)
            }
        }
        return flow
    }

    // 取單一房間：429 照 Retry-After 等完自動重打，只回傳最後一次的結果。
    // 要重打是因為進房時這個 GET 和抓歷史同時送出，歷史遇到 429 會等，這邊不等的話整頁還是錯誤畫面。
    // 其他結果（含 NetworkError / Unavailable）馬上回傳，讓使用者自己按重新載入
    override suspend fun room(publicId: String): RoomResult {
        var result = fetchRoom(publicId)
        for (retry in 0 until GET_MAX_RETRIES) {
            val error = (result as? RoomResult.Failure)?.error as? ApiError.RateLimited ?: break
            // 用 delay 所以可取消：呼叫端的 coroutine 被取消（離開房間）就不會再打
            delay(rateLimitWaitMillis(error, config.rateLimitJitterMillis()).milliseconds)
            result = fetchRoom(publicId)
        }
        return result
    }

    // 打一次 GET：404 room_not_found 轉成 NotFound，其他失敗原樣帶上去；
    // created_at 解析失敗當成 Failure（這裡在 CallAdapter 之後，不能丟例外否則會 crash）
    private suspend fun fetchRoom(publicId: String): RoomResult {
        return when (val result = remoteSource.getRoom(publicId)) {
            is ApiResult.Success -> {
                val dto = result.value
                try {
                    // 用 OffsetDateTime 才能同時吃 Z 與 +08:00；Instant.parse 只吃 Z
                    val createdAt = OffsetDateTime.parse(dto.createdAt).toInstant()
                    RoomResult.Success(
                        RoomDetail(
                            Room(dto.publicId, dto.roomName),
                            dto.ownerUsername,
                            createdAt
                        )
                    )
                } catch (e: DateTimeParseException) {
                    RoomResult.Failure(ApiError.Other(null))
                }
            }

            is ApiResult.Failure -> {
                val error = result.error
                if (error is ApiError.Other && error.code == "room_not_found") {
                    RoomResult.NotFound
                } else {
                    RoomResult.Failure(error)
                }
            }
        }
    }

    // 建立房間：把 API 結果轉成 CreateRoomResult，CreateRoomViewModel 依它決定畫面狀態；
    // 規則見 RoomRepositoryImplTest 開頭的表格
    override suspend fun createRoom(name: String): CreateRoomResult {
        return when (val result = remoteSource.createRoom(CreateRoomRequest(name))) {
            is ApiResult.Failure -> result.error.toCreateRoomResult()

            is ApiResult.Success -> {
                // 建立成功：讓 Home 列表的 PagingSource 失效，Pager 會重新載入第一頁
                pagingDataSource.invalidate()
                CreateRoomResult.Success(
                    Room(
                        name = result.value.roomName,
                        publicId = result.value.publicId,
                    )
                )
            }
        }
    }

    // 共用錯誤轉成 createRoom 的結果；特有的是 room_limit_reached 與 room_name_* 開頭的 code
    private fun ApiError.toCreateRoomResult(): CreateRoomResult = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code == "room_limit_reached") {
                CreateRoomResult.LimitReached
            } else if (code?.startsWith("room_name_") == true) {
                CreateRoomResult.InvalidName(code)
            } else {
                CreateRoomResult.Other(this)
            }
        }

        else -> CreateRoomResult.Other(this)
    }
}
