package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Inject

// 確認某個帳號的登入過期提示已顯示過，把它清掉
class DismissExpiredLoginUseCase @Inject constructor(private val repo: AuthRepository) {
    fun execute(userId: Long) {
        repo.dismissExpiredLogin(userId)
    }
}
