package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

// 目前使用中的帳號登入過期的提示狀態；沒有待顯示的提示時是 null
class ObserveExpiredLoginUseCase @Inject constructor(private val repo: AuthRepository) {
    fun execute(): StateFlow<ExpiredLogin?> {
        return repo.expiredLogin
    }
}
