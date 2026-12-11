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

// 房間訊息 list 的完整狀態（scan 的累加值）；除了畫面上的 list，還記住「順序不同也要算出同一份結果」需要的資訊
internal data class RoomMessagesState(
    // 畫面上的結果；null = 還沒有 list（歷史還沒回來）
    val result: RoomMessagesResult?,
    // 在這間房被 user_hidden 的使用者；之後才回來的歷史要把他們的訊息濾掉
    val hiddenUserIds: Set<Long>,
    // 還沒有 list 時收到的 Sent / Received 訊息；歷史回來時一起併進去
    val pending: List<Message>,
) {
    companion object {
        val Initial = RoomMessagesState(null, emptySet(), emptyList())
    }
}

/**
 * 把一個事件套用到房間的訊息狀態上，算出新的狀態。
 *
 * @param previous 上一次的回傳值；[RoomMessagesState.Initial] 代表什麼都還沒收到。
 * @param event 這次收到的事件；只會是這間房的（依房間過濾是呼叫端的工作，這裡不看 [MessageEvent.Sent.publicId]）。
 * @param selfId 目前使用者的 user id；null = 訪客或還不知道。
 * @return 新的狀態；其中 result 為 null 代表還沒有東西可以顯示（呼叫端會濾掉）。
 * @see ApplyMessageEventTest 各種情況的輸入和輸出範例
 */
internal fun applyMessageEvent(
    previous: RoomMessagesState,
    event: MessageEvent,
    selfId: Long?,
): RoomMessagesState {
    // 目前畫面上的訊息；null = 還沒有 list（歷史還沒回來，或抓失敗後只有錯誤頁）、emptyList = 有 list 但房間沒有訊息、非空 = 有訊息，三者是不同的畫面狀態
    val currentMsgs = if (previous.result is RoomMessagesResult.Success) {
        previous.result.messages
    } else {
        null
    }
    val result = when (event) {
        is MessageEvent.HistoryFailed -> if (currentMsgs != null) {
            // 已經有 list 就保留：一次失敗（例如 resync 重抓）不能把顯示中的訊息換成錯誤頁
            previous
        } else {
            previous.copy(
                result = event.result
            )
        }

        is MessageEvent.HistoryLoaded -> {
            // 歷史是快照，有沒有 list 都能用（沒有 list 時 currentMsgs 當空的）；
            // 先濾掉被隱藏者：晚回來的 GET 可能是 server 在 ban 之前就處理好的，不濾會把已移除的訊息加回來
            val refetched = event.messages.filterNot { msg -> previous.hiddenUserIds.contains(msg.userId) }
            val pending = previous.pending.filterNot { msg -> previous.hiddenUserIds.contains(msg.userId) }
            // 以重抓的歷史重建：漏收 user_hidden 時，重抓的歷史是唯一能修正的機會（server 歷史會濾掉被 ban 的作者）
            val rebuilt = rebuildFromRefetched(currentMsgs ?: emptyList(), refetched, selfId)
            // pending 不經過重建：它是抓取期間才到的訊息，可能還沒進這份快照；list 第一次出現的時刻一起併入
            val merged = mergeMessages(rebuilt, pending)

            previous.copy(
                result = RoomMessagesResult.Success(messages = merged),
                // pending 已併進 list，清空
                pending = emptyList(),
            )
        }

        is MessageEvent.Sent -> {
            // 加進來的訊息一律先過名單：server 沒有 unban frame（解除 ban 只是刪 role、不廣播），所以名單一直留到離開房間，
            // 不做「收到他的訊息就推論已解除 ban」這種隱含邏輯；代價：被解除 ban 的人新舊訊息都要重新進房才看得到；
            // 順便擋掉 ban 前一瞬間發出、廣播卻晚於 user_hidden 到的訊息
            if (previous.hiddenUserIds.contains(event.message.userId)) {
                previous
            } else if (currentMsgs == null) {
                // 畫面上還沒有 list（歷史還沒回來），先放 pending：增量不能自己建出 list，看起來會像完整的；用 mergeMessages 去重
                val pendingIds = mergeMessages(previous.pending, listOf(event.message))
                previous.copy(
                    pending = pendingIds,
                )
            } else {
                val msg = mergeMessages(currentMsgs, listOf(event.message))
                previous.copy(result = RoomMessagesResult.Success(messages = msg))
            }
        }

        is MessageEvent.Received -> {
            // 同 Sent：先過名單（名單不會解除，理由見 Sent）
            if (previous.hiddenUserIds.contains(event.message.userId)) {
                previous
            } else if (currentMsgs == null) {
                // 同 Sent：沒有 list 時放 pending
                val pendingIds = mergeMessages(previous.pending, listOf(event.message))
                previous.copy(
                    pending = pendingIds,
                )
            } else {
                // 有 list：直接加進去（mergeMessages 依 id 去重）
                val msg = mergeMessages(currentMsgs, listOf(event.message))
                previous.copy(result = RoomMessagesResult.Success(messages = msg))
            }
        }

        is MessageEvent.UserHidden -> {
            // 記進名單，之後晚回來的歷史與新訊息才會被擋（見 HistoryLoaded / Sent）
            val hiddenUserIds = previous.hiddenUserIds + event.userId
            // 立刻移除 list 與 pending 裡他的訊息：這個 frame 的目的就是移除畫面上的彈幕（server ws_protocol.go）
            val newResult = if (currentMsgs != null) {
                RoomMessagesResult.Success(currentMsgs.filterNot { it.userId == event.userId })
            } else {
                // 沒有 list 時 result 不動：不能把 NotFound / Failure 清成 null
                previous.result
            }
            previous.copy(
                result = newResult,
                hiddenUserIds = hiddenUserIds,
                pending = previous.pending.filterNot { it.userId == event.userId },
            )
        }
    }
    return result
}
