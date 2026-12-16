package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.StoredAccount
import io.github.jay41chen.danmaku.data.local.addOrMoveToFront
import io.github.jay41chen.danmaku.data.local.moveToFront
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.data.remote.dto.expiresAtMillis
import io.github.jay41chen.danmaku.data.remote.dto.toModel
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Clock
import javax.inject.Inject

internal class AuthRepositoryImpl @Inject constructor(
    private val remoteSource: AuthApi,
    private val localSource: AccountLocalDataSource,
    private val clock: Clock,
    private val sessionManager: TokenSessionManager,
) : AuthRepository {
    override val isLoggedIn: Flow<Boolean> = localSource.current.map { it != null }.distinctUntilChanged()

    override val expiredLogin: StateFlow<ExpiredLogin?> = sessionManager.expiredLogin

    override fun dismissExpiredLogin(userId: Long) {
        sessionManager.dismissExpiredLogin(userId)
    }

    override suspend fun login(username: String, password: String): LoginResult {
        val result = when (val loginResult = remoteSource.login(LoginRequest(username, password))) {
            is ApiResult.Failure -> loginResult
            is ApiResult.Success -> {
                val response = loginResult.value
                val token = AuthToken(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken,
                    expiresAtMillis = expiresAtMillis(clock, response.expiresIn),
                )
                // 登入成功的帳號放到清單最前面 = 成為目前使用中的帳號；同一個人再登入會取代舊的項目
                // update 只要記憶體更新就算成功，磁碟寫檔失敗由資料源自己吞掉（登入與持久化是兩件事），所以這裡不會丟 IOException
                localSource.update { addOrMoveToFront(it, StoredAccount(response.user.toModel(), token)) }
                // 重新登入成功 = 這個帳號的過期提示作廢；dismiss 只在 id 相同時才清
                sessionManager.dismissExpiredLogin(response.user.id)
                loginResult
            }
        }
        return when (result) {
            is ApiResult.Success -> LoginResult.Success(result.value.user.toModel())
            is ApiResult.Failure -> result.error.toLoginResult()
        }
    }

    override suspend fun switchAccount(userId: Long) {
        localSource.update { moveToFront(it, userId) }
    }

    // 登出目前使用中的帳號：作廢 server 端 refresh token 並從本機移除；失敗也會移除
    override suspend fun logout() {
        sessionManager.logout()
    }

    // 共用錯誤轉成 login 的錯誤；login 特有的只有 invalid_credentials（server 回 400 + code）
    private fun ApiError.toLoginResult(): LoginResult = when (this) {
        // login 帳密錯誤回 400，不會收到 401；萬一收到當成其他錯誤
        ApiError.Unauthorized -> LoginResult.Other(code = null)
        is ApiError.RateLimited -> LoginResult.RateLimited(retryAfterSeconds)
        ApiError.Unavailable -> LoginResult.Unavailable
        ApiError.NetworkError -> LoginResult.NetworkError
        is ApiError.Other ->
            if (code == "invalid_credentials") {
                LoginResult.InvalidCredentials
            } else {
                LoginResult.Other(code)
            }
    }
}
