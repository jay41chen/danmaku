package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 本機有沒有 token 的 Flow；session 層用它切 Login / Home
class ObserveLoggedInUseCase @Inject constructor(private val repo: AuthRepository) {
    fun run(): Flow<Boolean> {
        return repo.isLoggedIn
    }
}
