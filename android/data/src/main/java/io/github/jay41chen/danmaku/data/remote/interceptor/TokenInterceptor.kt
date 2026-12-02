package io.github.jay41chen.danmaku.data.remote.interceptor

import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

internal class TokenInterceptor @Inject constructor(
    private val localSource: TokenLocalDataSource,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = runBlocking { localSource.get() }
        if (token == null) {
            return chain.proceed(chain.request())
        }

        val request = chain.request().newBuilder().header(
            "Authorization", "Bearer ${token.accessToken}",
        ).build()
        return chain.proceed(request)
    }
}
