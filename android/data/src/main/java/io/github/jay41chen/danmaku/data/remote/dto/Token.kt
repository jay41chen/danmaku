package io.github.jay41chen.danmaku.data.remote.dto

import io.github.jay41chen.danmaku.data.local.AuthToken
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Duration

// POST /refresh 的 request body
@Serializable
internal class RefreshRequest(
    @SerialName("refresh_token")
    val refreshToken: String,
)

// POST /refresh 的 response：新的 token 組
@Serializable
internal class TokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("expires_in")
    val expiresIn: Long,
)

// 轉成本機存的 AuthToken
internal fun TokenResponse.toAuthToken(clock: Clock): AuthToken = AuthToken(
    accessToken = accessToken,
    refreshToken = refreshToken,
    expiresAtMillis = expiresAtMillis(clock, expiresIn),
)

// server 給相對秒數；在收到 response 的當下換成絕對時間，重開 app 後才有意義
internal fun expiresAtMillis(clock: Clock, expiresInSeconds: Long): Long =
    clock.millis() + Duration.ofSeconds(expiresInSeconds).toMillis()
