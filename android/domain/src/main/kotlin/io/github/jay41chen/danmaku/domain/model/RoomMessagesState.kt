package io.github.jay41chen.danmaku.domain.model

// roomMessages 的元素：Loaded 的 messages 依 id 由小到大排序（由 data 層排序），每次有變動就重新 emit；
// NotFound 表示房間不存在；Failed 帶 ApiError
sealed interface RoomMessagesState {
    // messages 依 id 由小到大排序，由 data 層處理；
    // effects：這一次事件要對彈幕做的事；只屬於這一次 emission，大多是空的
    // canLoadOlder：現在可以再要一頁更舊的（server 可能還有，而且 list 還沒滿到不能再往上接）
    // olderLoadStatus：「抓更舊一頁」的 request 目前的狀態
    data class Loaded(
        val messages: List<Message>,
        val effects: List<DanmakuEffect> = emptyList(),
        val canLoadOlder: Boolean = true,
        val olderLoadStatus: OlderLoadStatus = OlderLoadStatus.Idle,
    ) : RoomMessagesState
    // server 回 404 room_not_found：房間不存在（與一般失敗分開，UI 不給重試）
    data object NotFound : RoomMessagesState
    // 其他失敗（網路、5xx、回應格式錯誤等），共用的 ApiError 原樣帶上去
    data class Failed(val error: ApiError) : RoomMessagesState
}

// Idle：沒有在抓；Loading：request 進行中；Failed：上一次抓失敗（可以再送一次 LoadOlder）
enum class OlderLoadStatus { Idle, Loading, Failed }
