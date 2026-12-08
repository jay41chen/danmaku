package io.github.jay41chen.danmaku.domain.model

// roomMessages 的元素：Success 的 messages 依 id 由小到大排序（由 data 層排序），每次有變動就重新 emit；
// NotFound 表示房間不存在；Failure 帶 ApiError
sealed interface RoomMessagesResult {
    // messages 依 id 由小到大排序，由 data 層處理
    data class Success(val messages: List<Message>) : RoomMessagesResult
    // server 回 404 room_not_found：房間不存在（與一般失敗分開，UI 不給重試）
    data object NotFound : RoomMessagesResult
    // 其他失敗（網路、5xx、回應格式錯誤等），共用的 ApiError 原樣帶上去
    data class Failure(val error: ApiError) : RoomMessagesResult
}
