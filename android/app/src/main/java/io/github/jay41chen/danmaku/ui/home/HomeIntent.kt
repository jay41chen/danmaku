package io.github.jay41chen.danmaku.ui.home

// 首頁送給 HomeViewModel 的事件
sealed interface HomeIntent {
    // 按了登出（登出使用中的帳號）
    data object LogoutClicked : HomeIntent

    // 在帳號選單選了另一個帳號；current user 的 Flow 會跟著變，畫面自動更新
    data class AccountSelected(val userId: Long) : HomeIntent
}
