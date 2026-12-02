package io.github.jay41chen.danmaku.domain.model

sealed interface ApiError {
    data object Unauthorized : ApiError           // 401
    data class RateLimited(val retryAfterSeconds: Int) : ApiError
    data object Unavailable : ApiError            // 503
    data object NetworkError : ApiError
    data class Other(val code: String?) : ApiError
}