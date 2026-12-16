package io.github.jay41chen.danmaku.domain.model

// 房間裡的一則訊息；不放 createdAt（UI 不顯示）
// username 為 null 代表匿名或已刪除的發送者
// idempotencyKey：建立這則訊息時帶的 Idempotency-Key（沒帶、或來源是歷史 GET 時為 null）；UI 用它把 WebSocket 先到的訊息與自己的待送紀錄對上
data class Message(
    val id: Long,
    val userId: Long?,
    val username: String?,
    val content: String,
    val idempotencyKey: String? = null,
)
