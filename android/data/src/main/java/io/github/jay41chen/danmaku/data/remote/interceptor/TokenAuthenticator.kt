package io.github.jay41chen.danmaku.data.remote.interceptor

import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import javax.inject.Inject

// OkHttp 收到 401 時呼叫：refresh 成功就回「換了新 header 的 request」讓 OkHttp 重送，回 null = 放棄、把 401 交給呼叫端
internal class TokenAuthenticator @Inject constructor(
    private val refresher: TokenRefresher,
) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {

        if (response.priorResponse != null) {
            return null
        }
        val failedRequest = response.request
        val failedAccessToken = failedRequest.accessToken()
        if (failedAccessToken != null) {
            val newToken = runBlocking { refresher.refresh(failedAccessToken) } ?: return null
            return failedRequest.withAccessToken(newToken.accessToken)
        }
        return null
    }
}
