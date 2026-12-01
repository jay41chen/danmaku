package io.github.jay41chen.danmaku.data.local

internal class AuthToken(
    val accessToken: String,
    val refreshToken: String,
    // access token 的過期時間點（epoch 毫秒，用手機時鐘換算）；只是提示，最終以 server 回 401 為準
    val expiresAtMillis: Long,
)