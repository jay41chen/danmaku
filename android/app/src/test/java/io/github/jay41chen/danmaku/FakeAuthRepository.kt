package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

// 各 ViewModel 測試共用：login / me 都卡在 deferred 上，等測試手動 complete
class FakeAuthRepository : AuthRepository {
    val loggedIn = MutableStateFlow(false)
    override val isLoggedIn: Flow<Boolean> = loggedIn

    val calls = mutableListOf<Pair<String, String>>()
    var pending = CompletableDeferred<LoginResult>()

    var meCalls = 0
        private set
    var pendingMe = CompletableDeferred<ApiResult<User>>()

    var logoutCalls = 0
        private set

    override suspend fun login(username: String, password: String): LoginResult {
        calls += username to password
        return pending.await()
    }

    override suspend fun me(): ApiResult<User> {
        meCalls++
        return pendingMe.await()
    }

    override suspend fun logout() {
        logoutCalls++
    }

    // 完成目前這次 login call，並換一個新的 deferred 給下一次
    fun complete(result: LoginResult) {
        pending.complete(result)
        pending = CompletableDeferred()
    }

    // 完成目前這次 me call，並換一個新的 deferred 給下一次
    fun completeMe(result: ApiResult<User>) {
        pendingMe.complete(result)
        pendingMe = CompletableDeferred()
    }
}
