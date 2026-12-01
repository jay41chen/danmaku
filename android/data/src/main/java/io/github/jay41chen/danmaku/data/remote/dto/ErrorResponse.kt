package io.github.jay41chen.danmaku.data.remote.dto

import kotlinx.serialization.Serializable

@Serializable
class ErrorResponse(
    val error: ErrorDetail,
)

@Serializable
class ErrorDetail(
    val code: String,
    val message: String,
)
