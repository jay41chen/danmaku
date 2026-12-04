package io.github.jay41chen.danmaku

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

// ViewModel 測試共用：房間列表永遠是空的
class FakeRoomRepository : RoomRepository {
    override fun rooms(): Flow<PagingData<Room>> = flowOf(PagingData.empty())
}
