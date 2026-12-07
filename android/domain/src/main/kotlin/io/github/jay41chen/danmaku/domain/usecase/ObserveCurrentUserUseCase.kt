package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 目前登入者狀態的 Flow（Guest / Loading / Loaded / Failed）
class ObserveCurrentUserUseCase @Inject constructor(private val repo: UserRepository) {
    fun run(): Flow<CurrentUser> {
        return repo.currentUser
    }
}
