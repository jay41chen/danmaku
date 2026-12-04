package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.TokenResponse
import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.http.Body
import retrofit2.http.POST

// 給 TokenSessionManager 用（/refresh、/logout）；走沒有 interceptor / authenticator 的 client
// （換 token 的路和需要 token 的路分開，避免 /refresh 的 401 又觸發 refresh）
internal interface TokenApi {
    @POST("refresh")
    suspend fun refresh(@Body request: RefreshRequest): ApiResult<TokenResponse>

    // 作廢 server 上的 refresh token；成功回 204（token 不存在也是 204），不需要 Bearer
    @POST("logout")
    suspend fun logout(@Body request: RefreshRequest): ApiResult<Unit>
}
