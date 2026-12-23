package io.github.jay41chen.danmaku.domain.model

// roomMessages 的元素：Loaded 的 messages 依 id 由小到大排序（由 data 層排序），每次有變動就重新 emit；
// NotFound 表示房間不存在；Failed 帶 ApiError
sealed interface RoomMessagesState {
    // messages 依 id 由小到大排序，由 data 層處理；
    // effects：這一次事件要對彈幕做的事；只屬於這一次 emission，大多是空的
    // hasOlder：server 可能還有比 messages 最舊那則更舊的訊息
    data class Loaded(
        val messages: List<Message>,
        val effects: List<DanmakuEffect> = emptyList(),
        val hasOlder: Boolean = true,
    ) : RoomMessagesState
    // server 回 404 room_not_found：房間不存在（與一般失敗分開，UI 不給重試）
    data object NotFound : RoomMessagesState
    // 其他失敗（網路、5xx、回應格式錯誤等），共用的 ApiError 原樣帶上去
    data class Failed(val error: ApiError) : RoomMessagesState
}
