package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult

// 會改變房間訊息 list 的事件（roomMessages 管線的輸入），用「發生了什麼事」命名
internal sealed interface MessageEvent {
    // 歷史抓到了（快照：整間房最新的訊息）；messages 是 server 回傳的順序（新的在前），排序交給 mergeMessages
    data class HistoryLoaded(val messages: List<Message>) : MessageEvent

    // 歷史抓失敗；result 只會是 RoomMessagesResult.NotFound 或 RoomMessagesResult.Failure（型別沒擋，靠約定）
    data class HistoryFailed(val result: RoomMessagesResult) : MessageEvent

    // 自己送出成功的訊息（增量：只多了這一則）；publicId 用來在管線裡只留下這間房的
    data class Sent(val publicId: String, val message: Message) : MessageEvent

    // 從 WebSocket 收到的訊息（增量：只多了這一則）；來源已經只含這間房的，所以沒有 publicId
    data class Received(val message: Message) : MessageEvent

    // 這個使用者在這間房被封鎖了：要把他的訊息從 list 移除
    data class UserHidden(val userId: Long) : MessageEvent
}

/**
 * 把一個事件套用到房間的訊息 list 上，算出新的狀態。
 *
 * 用法：[MessageRepositoryImpl.roomMessages] 裡給 `scan` 當累加函式，每收到一個事件就呼叫一次，
 * 回傳值 emit 給 ViewModel 顯示：
 * ```
 * events.scan(null) { previous, event -> applyMessageEvent(previous, event) }.filterNotNull()
 * ```
 *
 * @param previous 上一次的回傳值；null 代表歷史還沒回來。
 * @param event 這次收到的事件；只會是這間房的（依房間過濾是呼叫端的工作，這裡不看 [MessageEvent.Sent.publicId]）。
 * @return 新的狀態；null 代表還沒有東西可以顯示（呼叫端會濾掉）。
 * @see ApplyMessageEventTest 各種情況的輸入和輸出範例
 */
internal fun applyMessageEvent(
    previous: RoomMessagesResult?,
    event: MessageEvent,
): RoomMessagesResult? {
    // currentMsgs 的三種值代表三種畫面狀態，不能混用：
    //   null           → 畫面上沒有 list（previous 是 null / NotFound / Failure）：失敗要顯示出來、送出不能套
    //   emptyList()    → 有 list 但還沒有訊息（Success([])，例如還沒人說話的房間）：失敗要忽略、送出可以加進去
    //   有內容的 list  → 有 list 有訊息：同上
    // 所以「沒有 list」只能用 null 表示。如果用 emptyList() 代表沒有，空房間重抓失敗時會被當成「沒有 list」而變成錯誤頁，
    // 送出也會在沒有歷史時建出一份只有一則訊息、看起來卻像完整的 list。
    val currentMsgs = if (previous is RoomMessagesResult.Success) {
        previous.messages
    } else {
        null
    }
    return when (event) {
        is MessageEvent.HistoryFailed -> {
            // 抓歷史失敗：畫面上已經有 list 就維持那份 list，不能因為一次失敗（例如 B2c 的 resync 重抓）把已經顯示的訊息換成錯誤頁；
            // 還沒有 list（載入中、找不到房間、上次也失敗）才把這次的失敗顯示出來
            if (currentMsgs != null) {
                RoomMessagesResult.Success(currentMsgs)
            } else {
                event.result
            }
        }

        is MessageEvent.HistoryLoaded -> {
            // 歷史是快照（整間房最新的訊息），所以不管之前有沒有 list 都能用：沒有就從空的開始，有就合併（同 id 以這次為準）
            RoomMessagesResult.Success(mergeMessages(currentMsgs ?: emptyList(), event.messages))
        }

        is MessageEvent.Sent -> {
            // Sent 只是增加一則訊息（增量），要有 list 才能加：畫面上還沒有 list（載入中、找不到房間、載入失敗）就忽略這則，維持 previous。
            // 用它從空的建出 list 會缺歷史、看起來卻像完整的
            if (currentMsgs == null) {
                previous
            } else {
                RoomMessagesResult.Success(mergeMessages(currentMsgs, listOf(event.message)))
            }
        }

        is MessageEvent.Received -> {
            // WS 收到的訊息是增量，同 Sent：畫面上沒有 list 就忽略；有就合併。自己送出的會同時從 POST 回應和 WS 回送進來，靠 mergeMessages 依 id 去重
            if (currentMsgs == null) {
                previous
            } else {
                RoomMessagesResult.Success(mergeMessages(currentMsgs, listOf(event.message)))
            }
        }

        is MessageEvent.UserHidden -> {
            // 沒有 list 就沒有東西可移除，回傳 previous（不能回 null：會把 NotFound / Failure 清成「還沒載入」）
            if (currentMsgs == null) {
                previous
            } else {
                RoomMessagesResult.Success(
                    currentMsgs
                        // 移除被 ban 那個人的訊息；userId 為 null 的訪客訊息不會被誤刪（null 不等於任何 id）
                        .filterNot { msg -> msg.userId == event.userId }
                )
            }
        }
    }
}
