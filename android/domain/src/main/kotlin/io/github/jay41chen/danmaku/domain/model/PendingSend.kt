package io.github.jay41chen.danmaku.domain.model

// 還沒確定送達的一則發送（outbox 的一筆紀錄）；key 同時是這筆紀錄的 id 與送給 server 的 Idempotency-Key，
// 所以同一筆重送用同一個 key，server 不會重複建立訊息
data class PendingSend(
    val key: String,
    val publicId: String,
    val content: String,
    // 按送出的那個帳號的 user id：重送要用當初按送出的帳號，不是現在的帳號（否則 A 失敗的訊息會在 B 登入後以 B 的名義送出）
    val ownerUserId: Long,
    val status: PendingSendStatus,
)

sealed interface PendingSendStatus {
    // 正在送（或等著送）
    data object Sending : PendingSendStatus

    // 送失敗：留著等使用者重送或刪除；error 給 UI 選文字
    data class Failed(val error: SendMessageResult.Error) : PendingSendStatus
}
