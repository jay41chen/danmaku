package io.github.jay41chen.danmaku.data.local

class AuthToken(
    val  accessToken: String,
    val refreshToken:String,
    val expiresInSeconds: Long,
)