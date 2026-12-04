package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.data.remote.dto.expiresAtMillis
import io.github.jay41chen.danmaku.data.remote.dto.toModel
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.model.map
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.time.Clock
import javax.inject.Inject

internal class AuthRepositoryImpl @Inject constructor(
    private val remoteSource: AuthApi,
    private val localSource: TokenLocalDataSource,
    private val clock: Clock,
    private val sessionManager: TokenSessionManager,
) : AuthRepository {
    override val isLoggedIn: Flow<Boolean> = localSource.token.map { it != null }

    override suspend fun login(username: String, password: String): LoginResult {
        val result = when (val loginResult = remoteSource.login(LoginRequest(username, password))) {
            is ApiResult.Failure -> loginResult
            is ApiResult.Success -> {
                val response = loginResult.value
                // 存 token 失敗：DataStore 寫檔失敗（IOException）當成 NetworkError，不會 crash（Q772、Q793）；
                // 代價是訊息會誤導成「請檢查網路」，但磁碟寫入失敗很少見
                try {
                    localSource.save(
                        AuthToken(
                            accessToken = response.accessToken,
                            refreshToken = response.refreshToken,
                            expiresAtMillis = expiresAtMillis(clock, response.expiresIn),
                        )
                    )
                    loginResult
                } catch (e: IOException) {
                    ApiResult.Failure(ApiError.NetworkError)
                }
            }
        }
        return when (result) {
            is ApiResult.Success -> LoginResult.Success(result.value.user.toModel())
            is ApiResult.Failure -> result.error.toLoginResult()
        }
    }

    override suspend fun me(): ApiResult<User> {
        // /me 沒有特有的錯誤，共用的 ApiError 原樣往上給
        return remoteSource.me().map { it.toModel() }
    }

    // 登出：作廢 server 端 refresh token 並清掉本機 token；失敗也會清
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
