package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import kotlinx.coroutines.flow.Flow

interface MessageRepository {
    // 發送一則訊息；content 原樣送出（不 trim），需要登入。
    // 只建立一筆待送紀錄（Sending）並在 app 層級的 scope 開始送，馬上返回；結果看 pendingSends 與 roomMessages，離開房間不會取消送出
    // ownerUserId = 按送出的帳號的 user id；這筆紀錄之後的送出與重送都固定用這個帳號的 token
    suspend fun send(publicId: String, content: String, ownerUserId: Long)

    // 重送一筆 Failed 的待送紀錄（沿用同一個 key）；紀錄不存在或不是 Failed 就什麼都不做
    suspend fun resend(key: String)

    // 刪掉一筆待送紀錄（不論狀態）
    suspend fun discard(key: String)

    // 這間房、這個帳號還沒送達的待送紀錄；每次變動 emit 一次完整的 list；
    // userId = 目前使用者的 user id，只回傳 ownerUserId == userId 的紀錄；null（訪客或還不知道）= 一律空 list
    fun pendingSends(publicId: String, userId: Long?): Flow<List<PendingSend>>

    // 房間的訊息 list：cold flow，每個 collector 各自一份 list；
    // 先抓歷史，再累積自己送出成功的訊息與 WebSocket 事件（別人的新訊息、被封鎖者的訊息移除、重新加入房間時重抓歷史）；
    // list 每次變動都重新 emit Loaded（依 id 由小到大排序）；取消 collect 就丟掉這份 list；
    // selfId = 目前使用者的 user id（null = 訪客或還不知道），用來忽略「關於自己」的 user_hidden
    // commands = 畫面下的指令（抓更舊一頁、回到最新一則）；collect 這份 list 的期間才會收
    fun roomMessages(
        publicId: String,
        selfId: Long?,
        commands: Flow<RoomMessagesCommand>,
    ): Flow<RoomMessagesState>
}
