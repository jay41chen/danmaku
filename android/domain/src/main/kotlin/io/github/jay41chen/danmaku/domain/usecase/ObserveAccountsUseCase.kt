package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 本機所有帳號的 Flow（最近使用的在最前面）
class ObserveAccountsUseCase @Inject constructor(private val repo: UserRepository) {
    fun execute(): Flow<List<User>> {
        return repo.accounts
    }
}
