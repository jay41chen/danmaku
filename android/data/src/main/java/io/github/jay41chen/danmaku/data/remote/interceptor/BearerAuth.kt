package io.github.jay41chen.danmaku.data.remote.interceptor

import okhttp3.Request

private const val AUTHORIZATION = "Authorization"
private const val BEARER_PREFIX = "Bearer "

// 複製一份帶指定 access token 的 request（覆蓋舊的 Authorization）
internal fun Request.withAccessToken(accessToken: String): Request {
    return newBuilder().header(AUTHORIZATION, "$BEARER_PREFIX$accessToken").build()
}

// 這個 request 帶的 access token；沒帶 → null
internal fun Request.accessToken(): String? {
    return headers[AUTHORIZATION]?.removePrefix(BEARER_PREFIX)
}