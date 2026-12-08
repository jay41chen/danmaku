package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.flow.Flow

interface MessageRepository {
    // 取得房間最近的訊息（最多 100 則、新的在前）；房間不存在回 NotFound，其他失敗回 Failure
    suspend fun history(publicId: String): RoomMessagesResult

    // 發送一則訊息；content 原樣送出（不 trim），需要登入
    suspend fun send(publicId: String, content: String): SendMessageResult

    // 房間的訊息 list：cold flow，每個 collector 各自一份 list；
    // 先抓歷史，再累積自己送出成功的訊息（B2c 之後加 WS 事件）；
    // list 每次變動都重新 emit Success（依 id 由小到大排序）；取消 collect 就丟掉這份 list
    fun roomMessages(publicId: String): Flow<RoomMessagesResult>
}
