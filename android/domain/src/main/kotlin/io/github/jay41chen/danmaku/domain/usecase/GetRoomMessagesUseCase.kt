package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

// 依 publicId 取得房間的歷史訊息
class GetRoomMessagesUseCase @Inject constructor(private val repo: MessageRepository) {
    suspend fun run(publicId: String): RoomMessagesResult {
        return repo.history(publicId)
    }
}
