package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import javax.inject.Inject

// 依 publicId 取得單一房間的詳細資料
class GetRoomUseCase @Inject constructor(private val repo: RoomRepository) {
    suspend fun execute(publicId: String): RoomResult {
        return repo.room(publicId)
    }
}
