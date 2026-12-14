package io.github.jay41chen.danmaku.domain.model

// 這一個事件要對彈幕做的事；只跟著這一次 emission，不存在累積的狀態裡
sealed interface DanmakuEffect {
    // 這則即時訊息要飛
    data class Launch(val message: Message) : DanmakuEffect

    // 這個使用者在這間房被隱藏：移除他正在飛的彈幕、之後不再發射他的訊息
    data class RemoveUser(val userId: Long) : DanmakuEffect
}
