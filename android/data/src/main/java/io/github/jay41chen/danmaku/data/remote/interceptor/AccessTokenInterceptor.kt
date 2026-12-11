package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import java.time.Clock
import java.time.Duration
import javax.inject.Inject

// 剩不到 60 秒就先換：避免送出去才 401、多跑一趟；時間只是提示，401 仍由 UnauthorizedRetryInterceptor 兜底（Q788）
private val PROACTIVE_REFRESH_MARGIN_MILLIS = Duration.ofSeconds(60).toMillis()

// 內層：每個 request 帶上 access token（快過期就先主動 refresh）；intercept 跑在 OkHttp 的背景執行緒，用 runBlocking 接 suspend 的 get() 是合理的（Q789）
// 用哪個帳號的 token：request 已經有 AccountTag（401 重送）就用 tag 指定的帳號；沒有就用目前使用中的帳號，並把 tag 掛上去
internal class AccessTokenInterceptor @Inject constructor(
    private val localSource: AccountLocalDataSource,
    private val sessionManager: TokenSessionManager,
    private val clock: Clock,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val tag = request.tag(AccountTag::class.java)
        val account = runBlocking {
            if (tag != null) localSource.get(tag.userId) else localSource.current()
        }
        if (account == null) {
            return chain.proceed(request)
        }
        val userId = account.user.id
        val token = account.token
        // 剩下的時間 = expiresAt - now；≤ 邊界就主動 refresh。換不到（null）就照帶舊的，讓 server 判斷（Q798 A）
        val tokenToUse = if (token.expiresAtMillis - clock.millis() <= PROACTIVE_REFRESH_MARGIN_MILLIS) {
            runBlocking { sessionManager.refresh(userId, token.accessToken) } ?: token
        } else {
            token
        }
        return chain.proceed(
            request.newBuilder()
                .tag(AccountTag::class.java, AccountTag(userId))
                .build()
                .withAccessToken(tokenToUse.accessToken)
        )
    }
}
