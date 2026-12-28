package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// 各 ViewModel 測試共用：login 卡在 deferred 上，等測試手動 complete
class FakeAuthRepository : AuthRepository {
    val expired = MutableStateFlow<ExpiredLogin?>(null)
    override val expiredLogin: StateFlow<ExpiredLogin?> = expired

    val dismissCalls = mutableListOf<Long>()

    override fun dismissExpiredLogin(userId: Long) {
        dismissCalls += userId
    }

    data class LoginCall(val username: String, val password: String, val captchaToken: String?)

    val calls = mutableListOf<LoginCall>()

    // 先排好的回應：有就照順序直接回，空了才卡在 pending 上
    val queuedResults = ArrayDeque<LoginResult>()
    var pending = CompletableDeferred<LoginResult>()

    var logoutCalls = 0
        private set

    override suspend fun login(username: String, password: String, captchaToken: String?): LoginResult {
        calls += LoginCall(username, password, captchaToken)
        return queuedResults.removeFirstOrNull() ?: pending.await()
    }

    val switchCalls = mutableListOf<Long>()

    override suspend fun switchAccount(userId: Long) {
        switchCalls += userId
    }

    override suspend fun logout() {
        logoutCalls++
    }

    // 完成目前這次 login call，並換一個新的 deferred 給下一次
    fun complete(result: LoginResult) {
        pending.complete(result)
        pending = CompletableDeferred()
    }
}
