package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

// 在指定房間發送一則訊息
class SendMessageUseCase @Inject constructor(private val repo: MessageRepository) {
    suspend fun run(publicId: String, content: String): SendMessageResult {
        return repo.send(publicId, content)
    }
}
