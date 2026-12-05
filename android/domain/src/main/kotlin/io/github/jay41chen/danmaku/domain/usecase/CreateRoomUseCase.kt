package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import javax.inject.Inject

// 以指定名稱建立房間
class CreateRoomUseCase @Inject constructor(private val repo: RoomRepository) {
    suspend fun execute(name: String): CreateRoomResult {
        return repo.createRoom(name)
    }
}
