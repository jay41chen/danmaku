package io.github.jay41chen.danmaku.data.remote.interceptor

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

// 外層：收到 401 就用失敗那次帶的 access token，叫 TokenSessionManager 換「那個 request 所屬帳號」的新 token，成功就再走一次內層
// （AccessTokenInterceptor 會依 AccountTag 從本機讀到那個帳號的新 token 帶上，這裡不碰 header）；只重試一次
internal class UnauthorizedRetryInterceptor @Inject constructor(
    private val sessionManager: TokenSessionManager,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code != 401) {
            return response
        }
        // tag 和 Authorization 都是內層加上去的，所以從 response.request 讀；任一個沒有 = 這個 request 沒帶帳號，不換
        val userId = response.request.tag(AccountTag::class.java)?.userId ?: return response
        val accessToken = response.request.accessToken() ?: return response
        runBlocking { sessionManager.refresh(userId, accessToken) } ?: return response
        // 丟掉的 response 一定要關，不然連線不會還回連線池
        response.close()
        // 重走內層：用 chain.request() 加上 tag，不能直接重送 response.request ——
        // 它帶著 OkHttp bridge 加的 header（例如 Accept-Encoding），帶著的話 OkHttp 不會自動解 gzip
        return chain.proceed(
            chain.request().newBuilder().tag(AccountTag::class.java, AccountTag(userId)).build()
        )
    }
}
