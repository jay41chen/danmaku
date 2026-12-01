package io.github.jay41chen.danmaku.data.local

internal class AuthToken(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long,
)