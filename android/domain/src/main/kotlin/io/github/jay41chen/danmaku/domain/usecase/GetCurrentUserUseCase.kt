package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

// 取回目前登入的 user（/me）
class GetCurrentUserUseCase @Inject constructor(private val repo: AuthRepository) {
    suspend fun run(): ApiResult<User> {
        return repo.me()
    }
}
