package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import java.time.Clock
import java.time.Duration
import javax.inject.Inject

// 剩不到 60 秒就先換：避免送出去才 401、多跑一趟；時間只是提示，401 仍由 UnauthorizedRetryInterceptor 兜底（Q788）
private val PROACTIVE_REFRESH_MARGIN_MILLIS = Duration.ofSeconds(60).toMillis()

// 內層：每個 request 帶上 access token（快過期就先主動 refresh）；intercept 跑在 OkHttp 的背景執行緒，用 runBlocking 接 suspend 的 get() 是合理的（Q789）
internal class AccessTokenInterceptor @Inject constructor(
    private val localSource: TokenLocalDataSource,
    private val sessionManager: TokenSessionManager,
    private val clock: Clock,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = runBlocking { localSource.get() }
        if (token == null) {
            return chain.proceed(chain.request())
        }
        // 剩下的時間 = expiresAt - now；≤ 邊界就主動 refresh。換不到（null）就照帶舊的，讓 server 判斷（Q798 A）
        val tokenToUse = if (token.expiresAtMillis - clock.millis() <= PROACTIVE_REFRESH_MARGIN_MILLIS) {
            runBlocking { sessionManager.refresh(token.accessToken) } ?: token
        } else {
            token
        }
        return chain.proceed(chain.request().withAccessToken(tokenToUse.accessToken))
    }
}
