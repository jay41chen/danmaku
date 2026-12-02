package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.RefreshApi
import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.toAuthToken
import io.github.jay41chen.danmaku.data.remote.safeApiCall
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

// 換 access token 的唯一入口：UnauthorizedRetryInterceptor（收到 401）和 AccessTokenInterceptor（快過期）共用；
// @Singleton：全 app 只有一把鎖，同一時間只會有一個 /refresh（Q787：同一個 refresh token 用兩次會被 server 當成盜用、全部撤銷）
@Singleton
internal class TokenRefresher @Inject constructor(
    private val refreshApi: RefreshApi,
    private val localSource: TokenLocalDataSource,
    private val clock: Clock,
    private val errorJson: Json,
) {
    private val mutex = Mutex()

    suspend fun refresh(failedAccessToken: String): AuthToken? {
        return mutex.withLock {
            val localToken = localSource.get()
            if (localToken == null) {
                // 沒refresh token，無法打api換access token
                return null
            } else if (localToken.accessToken != failedAccessToken) {
                // access token換過了
                return localToken
            }

            val result =
                safeApiCall(errorJson = errorJson) { refreshApi.refresh(RefreshRequest(localToken.refreshToken)) }
            when (result) {
                is ApiResult.Success -> {
                    val newToken = result.value.toAuthToken(clock)
                    localSource.save(newToken)
                    newToken
                }

                is ApiResult.Failure -> {
                    // refresh token 失效（過期、被撤銷、duplicate use）→ 清掉，session 層看到 token 變 null 會導回登入頁
                    // 其他失敗（沒網路、5xx）是暫時的，不清 token，不能因此把使用者登出
                    if (result.error == ApiError.Unauthorized) {
                        localSource.clear()
                    }
                    null
                }
            }
        }
    }
}
