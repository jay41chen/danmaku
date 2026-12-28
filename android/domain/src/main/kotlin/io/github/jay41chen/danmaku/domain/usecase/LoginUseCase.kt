package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

class LoginUseCase @Inject constructor(private val repo: AuthRepository) {
    suspend fun execute(username: String, password: String, captchaToken: String? = null): LoginResult {
        return repo.login(username, password, captchaToken)
    }
}