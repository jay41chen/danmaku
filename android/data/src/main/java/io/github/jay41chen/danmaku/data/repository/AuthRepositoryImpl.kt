package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.data.remote.dto.toModel
import io.github.jay41chen.danmaku.data.remote.interceptor.TokenSessionManager
import io.github.jay41chen.danmaku.data.remote.safeApiCall
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Duration
import javax.inject.Inject

internal class AuthRepositoryImpl @Inject constructor(
    private val remoteSource: AuthApi,
    private val localSource: TokenLocalDataSource,
    private val clock: Clock,
    private val errorJson: Json,
    private val sessionManager: TokenSessionManager,
) : AuthRepository {
    override val isLoggedIn: Flow<Boolean> = localSource.token.map { it != null }

    override suspend fun login(username: String, password: String): LoginResult {
        // 存 token 放在 block 裡：DataStore 寫檔失敗（IOException）會被 safeApiCall 接住變成 NetworkError，不會 crash（Q772、Q793）；
        // 代價是訊息會誤導成「請檢查網路」，但磁碟寫入失敗很少見
        val result = safeApiCall(errorJson) {
            val response = remoteSource.login(LoginRequest(username, password))
            localSource.save(
                AuthToken(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken,
                    // server 給相對秒數；在收到 response 的當下換成絕對時間，重開 app 後才有意義
                    expiresAtMillis = clock.millis() + Duration.ofSeconds(response.expiresIn)
                        .toMillis(),
                )
            )
            response
        }
        return when (result) {
            is ApiResult.Success -> LoginResult.Success(result.value.user.toModel())
            is ApiResult.Failure -> result.error.toLoginResult()
        }
    }

    override suspend fun me(): ApiResult<User> {
        val result = safeApiCall(errorJson) { remoteSource.me() }
        return when (result) {
            is ApiResult.Success -> ApiResult.Success(result.value.toModel())
            // /me 沒有特有的錯誤，共用的 ApiError 原樣往上給
            is ApiResult.Failure -> result
        }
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
            if (code == "invalid_credentials") LoginResult.InvalidCredentials else LoginResult.Other(
                code
            )
    }


}
