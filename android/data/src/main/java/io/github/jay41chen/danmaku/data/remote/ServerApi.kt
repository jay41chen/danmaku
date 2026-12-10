package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.http.GET

// 問 server 醒了沒；成功回 204 No Content。
// 由 @UnauthClient 的純 OkHttp（沒有任何 interceptor）送出，所以不帶 Bearer、也不會觸發 refresh
internal interface ServerApi {
    @GET("ping")
    suspend fun ping(): ApiResult<Unit>
}
