package io.github.jay41chen.danmaku.ui.createroom

// 建立房間頁送給 CreateRoomViewModel 的事件
sealed interface CreateRoomIntent {
    data class NameChanged(val name: String) : CreateRoomIntent

    // 按了建立按鈕或 IME Done
    data object SubmitClicked : CreateRoomIntent
}
