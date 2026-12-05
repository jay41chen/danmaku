package io.github.jay41chen.danmaku.domain.repository

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomResult
import kotlinx.coroutines.flow.Flow

interface RoomRepository {
    fun rooms(): Flow<PagingData<Room>>

    // 熱門房間（依目前人數前 N 名），訂閱期間定期重抓；每次結果（成功或失敗）都 emit 一次
    fun popularRooms(): Flow<ApiResult<List<PopularRoom>>>

    // 取得單一房間的詳細資料；房間不存在回 NotFound，其他失敗回 Failure
    suspend fun room(publicId: String): RoomResult

    // 建立房間；成功時列表要失效重載，失敗依原因分成名稱不合規定、已達上限、其他
    suspend fun createRoom(name: String): CreateRoomResult
}
