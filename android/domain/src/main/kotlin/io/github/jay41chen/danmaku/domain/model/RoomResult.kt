package io.github.jay41chen.danmaku.domain.model

sealed interface RoomResult {
    data class Success(val detail: RoomDetail) : RoomResult
    // server 回 404 room_not_found：房間不存在（與一般失敗分開，UI 不給重試）
    data object NotFound : RoomResult
    // 其他失敗（網路、5xx、回應格式錯誤等），共用的 ApiError 原樣帶上去
    data class Failure(val error: ApiError) : RoomResult
}
