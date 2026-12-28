package io.github.jay41chen.danmaku.domain.model

sealed interface ApiError {
    data object Unauthorized : ApiError           // 401
    data class RateLimited(val retryAfterSeconds: Int) : ApiError
    data class CaptchaRequired(val siteKey: String) : ApiError   // 429 captcha_required（只有 login 會收到）
    data object Unavailable : ApiError            // 503
    data object NetworkError : ApiError
    data class Other(val code: String?) : ApiError
}