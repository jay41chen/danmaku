package io.github.jay41chen.danmaku.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class LoginRequest(
    val username: String,
    val password: String,
    // null 時整個欄位不送（Json 的 encodeDefaults 是 false）
    @SerialName("captcha_token")
    val captchaToken: String? = null,
)

@Serializable
internal class LoginResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("expires_in")
    val expiresIn: Long,
    @SerialName("user")
    val user: UserResponse,
)