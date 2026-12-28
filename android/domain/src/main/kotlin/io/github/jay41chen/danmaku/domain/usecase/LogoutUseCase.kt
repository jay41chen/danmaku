package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

// 登出目前使用中的帳號：作廢 server 端 refresh token 並從本機移除
class LogoutUseCase @Inject constructor(private val repo: AuthRepository) {
    suspend fun execute() {
        return repo.logout()
    }
}
