package io.github.jay41chen.danmaku.domain.model

// 房間裡的一則訊息；不放 createdAt（UI 不顯示）
// username 為 null 代表匿名或已刪除的發送者
data class Message(
    val id: Long,
    val userId: Long?,
    val username: String?,
    val content: String,
)
