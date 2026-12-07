package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.UserRepository
import javax.inject.Inject

// 重打 /me（只有 Failed 時有效）
class RetryCurrentUserUseCase @Inject constructor(private val repo: UserRepository) {
    fun run() {
        repo.retry()
    }
}
