package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.flow.Flow

interface MessageRepository {
    // 發送一則訊息；content 原樣送出（不 trim），需要登入
    suspend fun send(publicId: String, content: String): SendMessageResult

    // 房間的訊息 list：cold flow，每個 collector 各自一份 list；
    // 先抓歷史，再累積自己送出成功的訊息與 WebSocket 事件（別人的新訊息、被封鎖者的訊息移除、重新加入房間時重抓歷史）；
    // list 每次變動都重新 emit Success（依 id 由小到大排序）；取消 collect 就丟掉這份 list；
    // selfId = 目前使用者的 user id（null = 訪客或還不知道），用來忽略「關於自己」的 user_hidden
    fun roomMessages(publicId: String, selfId: Long?): Flow<RoomMessagesResult>
}
