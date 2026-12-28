package io.github.jay41chen.danmaku.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class ErrorResponse(
    val error: ErrorDetail,
)

@Serializable
internal class ErrorDetail(
    val code: String,
    val message: String,
    // 只有 captcha_required 帶
    @SerialName("captcha_site_key")
    val captchaSiteKey: String? = null,
)
