package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 目前登入者狀態的 Flow（Guest / LoggedIn）
class ObserveAccountStateUseCase @Inject constructor(private val repo: UserRepository) {
    fun execute(): Flow<AccountState> {
        return repo.accountState
    }
}
