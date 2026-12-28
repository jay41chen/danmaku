package io.github.jay41chen.danmaku.ui.wake

// 啟動閘門畫面送給 WakeGateViewModel 的事件
sealed interface WakeGateIntent {
    // 在失敗畫面按了重試
    data object RetryClicked : WakeGateIntent
}
