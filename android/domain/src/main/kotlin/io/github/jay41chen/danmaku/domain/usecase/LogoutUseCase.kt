package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

// 登出：作廢 server 端 refresh token 並清掉本機 token
class LogoutUseCase @Inject constructor(private val repo: AuthRepository) {
    suspend fun run() {
        return repo.logout()
    }
}
