package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// 各 ViewModel 測試共用：login 卡在 deferred 上，等測試手動 complete
class FakeAuthRepository : AuthRepository {
    val loggedIn = MutableStateFlow(false)
    override val isLoggedIn: Flow<Boolean> = loggedIn

    val expired = MutableStateFlow<ExpiredLogin?>(null)
    override val expiredLogin: StateFlow<ExpiredLogin?> = expired

    val dismissCalls = mutableListOf<Long>()

    override fun dismissExpiredLogin(userId: Long) {
        dismissCalls += userId
    }

    val calls = mutableListOf<Pair<String, String>>()
    var pending = CompletableDeferred<LoginResult>()

    var logoutCalls = 0
        private set

    override suspend fun login(username: String, password: String): LoginResult {
        calls += username to password
        return pending.await()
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
