package io.github.jay41chen.danmaku.domain.usecase

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 觀察房間列表（分頁）
class ObserveRoomsUseCase @Inject constructor(private val repo: RoomRepository) {
    fun execute(): Flow<PagingData<Room>> {
        return repo.rooms()
    }
}
