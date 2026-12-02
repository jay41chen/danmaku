package io.github.jay41chen.danmaku.data.remote.interceptor

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

// 外層：收到 401 就用失敗那次帶的 access token 叫 TokenSessionManager 換新的，成功就再走一次內層
// （AccessTokenInterceptor 會從本機讀到新 token 帶上，這裡不碰 header）；只重試一次
internal class UnauthorizedRetryInterceptor @Inject constructor(
    private val sessionManager: TokenSessionManager,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code != 401) {
            return response
        }
        val accessToken = response.request.accessToken() ?: return response
        runBlocking { sessionManager.refresh(accessToken) } ?: return response
        // 丟掉的 response 一定要關，不然連線不會還回連線池
        response.close()
        // 重走內層：AccessTokenInterceptor 會從本機讀到新 token 帶上，這裡不碰 header
        return chain.proceed(chain.request())
    }
}
