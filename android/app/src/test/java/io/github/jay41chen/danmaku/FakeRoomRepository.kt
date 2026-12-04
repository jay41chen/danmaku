package io.github.jay41chen.danmaku

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

// ViewModel 測試共用：房間列表永遠是空的；熱門預設沒有資料，要測熱門時傳入自己的 Flow
class FakeRoomRepository(
    private val popular: Flow<ApiResult<List<PopularRoom>>> = emptyFlow(),
) : RoomRepository {
    override fun rooms(): Flow<PagingData<Room>> = flowOf(PagingData.empty())

    // 回傳建構時給的熱門 Flow
    override fun popularRooms(): Flow<ApiResult<List<PopularRoom>>> = popular
}
