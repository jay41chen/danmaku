package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

class ObservePopularRoomsUseCase @Inject constructor(private val repo: RoomRepository) {
    fun execute(): Flow<ApiResult<List<PopularRoom>>> {
        return repo.popularRooms()
    }
}
