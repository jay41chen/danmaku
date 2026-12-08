package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult

interface MessageRepository {
    // 取得房間最近的訊息（最多 100 則、新的在前）；房間不存在回 NotFound，其他失敗回 Failure
    suspend fun history(publicId: String): RoomMessagesResult

    // 發送一則訊息；content 原樣送出（不 trim），需要登入
    suspend fun send(publicId: String, content: String): SendMessageResult
}
