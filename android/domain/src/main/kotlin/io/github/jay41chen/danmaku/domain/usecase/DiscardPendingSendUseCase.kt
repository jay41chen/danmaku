package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

// 刪掉一筆待送紀錄
class DiscardPendingSendUseCase @Inject constructor(private val repo: MessageRepository) {
    suspend fun execute(key: String) {
        repo.discard(key)
    }
}
