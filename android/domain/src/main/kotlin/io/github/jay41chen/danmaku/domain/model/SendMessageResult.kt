package io.github.jay41chen.danmaku.domain.model

sealed interface SendMessageResult {
    // PendingSendStatus.Failed 帶的失敗原因；UI 用它選文字
    sealed interface Error : SendMessageResult

    // 400 content_*：內容不合規定；code 給 UI 選字串
    data class InvalidContent(val code: String) : Error

    // 429：發送太頻繁
    data class RateLimited(val retryAfterSeconds: Int) : Error

    // 404 room_not_found：房間不存在
    data object RoomNotFound : Error

    // 其他失敗（網路、5xx、401、invalid_json 等），共用的 ApiError 原樣帶上去
    data class Failure(val error: ApiError) : Error
}
