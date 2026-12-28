package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

// 切換使用中的帳號
class SwitchAccountUseCase @Inject constructor(private val repo: AuthRepository) {
    suspend fun execute(userId: Long) {
        repo.switchAccount(userId)
    }
}
