package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

// 重送一筆失敗的待送紀錄（同一個 key）
class ResendMessageUseCase @Inject constructor(private val repo: MessageRepository) {
    suspend fun execute(key: String) {
        repo.resend(key)
    }
}
