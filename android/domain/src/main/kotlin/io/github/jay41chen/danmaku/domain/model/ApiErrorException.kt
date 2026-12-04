package io.github.jay41chen.danmaku.domain.model

// Paging 的 LoadResult.Error 只能放 Throwable，所以用這個把 ApiError 帶到 UI
class ApiErrorException(val error: ApiError) : Exception()
