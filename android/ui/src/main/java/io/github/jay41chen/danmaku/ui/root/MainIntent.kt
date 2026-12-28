package io.github.jay41chen.danmaku.ui.root

// App 外殼送給 MainViewModel 的事件
sealed interface MainIntent {
    // UI 已經顯示完這個帳號的過期提示
    data class ExpiredLoginShown(val userId: Long) : MainIntent
}
