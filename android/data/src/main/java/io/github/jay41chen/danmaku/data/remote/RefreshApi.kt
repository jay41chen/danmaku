package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.RefreshRequest
import io.github.jay41chen.danmaku.data.remote.dto.TokenResponse
import retrofit2.http.Body
import retrofit2.http.POST

// 只給 TokenRefresher 用；走沒有 interceptor / authenticator 的 client
// （換 token 的路和需要 token 的路分開，避免 /refresh 的 401 又觸發 refresh）
internal interface RefreshApi {
    @POST("refresh")
    suspend fun refresh(@Body request: RefreshRequest): TokenResponse
}
