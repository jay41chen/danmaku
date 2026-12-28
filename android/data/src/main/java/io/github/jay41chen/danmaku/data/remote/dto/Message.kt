package io.github.jay41chen.danmaku.data.remote.dto

import io.github.jay41chen.danmaku.domain.model.Message
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// created_at 不對應：UI 不顯示，Json 有 ignoreUnknownKeys
@Serializable
internal class MessageDto(
    @SerialName("id")
    val id: Long,
    // 匿名或已刪除的發送者為 null
    @SerialName("user_id")
    val userId: Long? = null,
    @SerialName("username")
    val username: String? = null,
    @SerialName("content")
    val content: String,
    // 建立這則訊息時帶的 Idempotency-Key；沒帶、或來自歷史 GET 時沒有這個欄位
    @SerialName("idempotency_key")
    val idempotencyKey: String? = null,
)

// DTO → domain 的轉換放在 data 層，domain 不知道 DTO
internal fun MessageDto.toMessage(): Message = Message(
    id = id,
    userId = userId,
    username = username,
    content = content,
    idempotencyKey = idempotencyKey,
)

// POST /rooms/{public_id}/messages 的 request body
@Serializable
internal class SendMessageRequest(
    @SerialName("content")
    val content: String,
)
