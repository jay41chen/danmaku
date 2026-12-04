package io.github.jay41chen.danmaku.domain.model

sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

// 成功時轉換 value，失敗原樣傳下去（Failure 是 ApiResult<Nothing>，可以當任何 ApiResult<R>）
inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Success -> ApiResult.Success(transform(value))
    is ApiResult.Failure -> this
}
