package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState

// 會改變房間訊息 list 的事件（roomMessages 管線的輸入），用「發生了什麼事」命名
internal sealed interface MessageEvent {
    // 歷史抓到了（快照：整間房最新的訊息）；messages 是 server 回傳的順序（新的在前），排序交給 mergeMessages
    // hasOlder：server 上有沒有比這一頁更舊的訊息
    data class HistoryLoaded(val messages: List<Message>, val hasOlder: Boolean) : MessageEvent

    // 歷史抓失敗；result 只會是 RoomMessagesState.NotFound 或 RoomMessagesState.Failed（型別沒擋，靠約定）
    data class HistoryFailed(val result: RoomMessagesState) : MessageEvent

    // 自己送出成功的訊息（增量：只多了這一則）；publicId 用來在管線裡只留下這間房的
    data class Sent(val publicId: String, val message: Message) : MessageEvent

    // 從 WebSocket 收到的訊息（增量：只多了這一則）；來源已經只含這間房的，所以沒有 publicId
    data class Received(val message: Message) : MessageEvent

    // 這個使用者在這間房被封鎖了：要把他的訊息從 list 移除
    data class UserHidden(val userId: Long) : MessageEvent

    // 開始抓更舊的一頁（request 還沒回來）
    data object OlderLoadStarted : MessageEvent

    // 抓更舊的一頁失敗（重試用完或不重試的失敗）
    data object OlderLoadFailed : MessageEvent

    // 往上捲抓到了更舊的一頁；messages 是 server 回傳的原始內容（新的在前，還沒濾掉被隱藏者）
    // hasOlder：server 上有沒有比這一頁更舊的訊息
    data class OlderLoaded(val messages: List<Message>, val hasOlder: Boolean) : MessageEvent

    // 使用者回到了最新一則
    data object ReturnedToNewest : MessageEvent
}

// 房間訊息 list 的完整狀態（scan 的累加值）；除了畫面上的 list，還記住「順序不同也要算出同一份結果」需要的資訊
internal data class MessageListState(
    // 畫面上的結果；null = 還沒有 list（歷史還沒回來）
    val result: RoomMessagesState?,
    // 在這間房被 user_hidden 的使用者；之後才回來的歷史要把他們的訊息濾掉
    val hiddenUserIds: Set<Long>,
    // 還沒有 list 時收到的 Sent / Received 訊息；歷史回來時一起併進去
    val buffered: List<Message>,
    // list 目前最多保留幾則
    val limit: Int = MAX_MESSAGES,
    // server 可能還有比 list 最舊那則更舊的訊息
    val hasOlder: Boolean = true,
    // 「抓更舊一頁」的 request 目前的狀態
    val olderLoadStatus: OlderLoadStatus = OlderLoadStatus.Idle,
) {
    companion object {
        val Initial = MessageListState(null, emptySet(), emptyList())
    }
}

// reducer 的回傳值：新狀態＋這個事件的 effects；effects 不放進 state，回傳 previous 時不可能把上一次的帶過來
internal data class MessageUpdate(
    val state: MessageListState,
    val effects: List<DanmakuEffect>,
)

/**
 * 把一個事件套用到房間的訊息狀態上，算出新的狀態與這個事件的 effects。
 *
 * @param previous 上一次的回傳值；[MessageListState.Initial] 代表什麼都還沒收到。
 * @param event 這次收到的事件；只會是這間房的（依房間過濾是呼叫端的工作，這裡不看 [MessageEvent.Sent.publicId]）。
 * @param selfId 目前使用者的 user id；null = 訪客或還不知道。
 * @return 新的狀態＋這個事件的 effects；其中 state.result 為 null 代表還沒有東西可以顯示（呼叫端會濾掉）。
 * @see ApplyMessageEventTest 各種情況的輸入和輸出範例
 */
internal fun applyMessageEvent(
    previous: MessageListState,
    event: MessageEvent,
    selfId: Long?,
): MessageUpdate {
    // 目前畫面上的訊息；null = 還沒有 list（歷史還沒回來，或抓失敗後只有錯誤頁）、emptyList = 有 list 但房間沒有訊息、非空 = 有訊息，三者是不同的畫面狀態
    val displayedMessages = if (previous.result is RoomMessagesState.Loaded) {
        previous.result.messages
    } else {
        null
    }
    return when (event) {
        is MessageEvent.HistoryFailed -> if (displayedMessages != null) {
            // 已經有 list 就保留：一次失敗（例如 resync 重抓）不能把顯示中的訊息換成錯誤頁
            MessageUpdate(previous, emptyList())
        } else {
            MessageUpdate(previous.copy(result = event.result), emptyList())
        }

        is MessageEvent.HistoryLoaded -> {
            // 歷史是快照，有沒有 list 都能用（沒有 list 時 displayedMessages 當空的）；
            // 先濾掉被隱藏者：晚回來的 GET 可能是 server 在 ban 之前就處理好的，不濾會把已移除的訊息加回來
            val refetched =
                event.messages.filterNot { msg -> previous.hiddenUserIds.contains(msg.userId) }
            val buffered =
                previous.buffered.filterNot { msg -> previous.hiddenUserIds.contains(msg.userId) }
            // 以重抓的歷史重建：漏收 user_hidden 時，重抓的歷史是唯一能修正的機會（server 歷史會濾掉被 ban 的作者）
            val rebuilt = rebuildFromRefetched(displayedMessages ?: emptyList(), refetched, selfId)
            // buffered 不經過重建：它是抓取期間才到的訊息，可能還沒進這份快照；list 第一次出現的時刻一起併入
            val merged = mergeMessages(rebuilt, buffered, limit = Int.MAX_VALUE)
            // event.hasOlder 講的是「比這一頁更舊」；list 可能還留著比這一頁更舊的訊息，那就沿用原本的值
            val pageOldestId = event.messages.minOfOrNull { it.id }
            val keepsOlderThanPage = pageOldestId != null && merged.any { it.id < pageOldestId }
            val hasOlder = when {
                !event.hasOlder -> false
                keepsOlderThanPage -> previous.hasOlder
                else -> true
            }

            MessageUpdate(
                // buffered 已併進 list，清空
                state = withTrimmedMessages(previous, merged, previous.limit, hasOlder)
                    .copy(buffered = emptyList()),
                effects = emptyList(),
            )
        }

        is MessageEvent.Sent -> addLiveMessage(previous, displayedMessages, event.message)
        is MessageEvent.Received -> addLiveMessage(previous, displayedMessages, event.message)

        is MessageEvent.UserHidden -> {
            // 記進名單，之後晚回來的歷史與新訊息才會被擋（見 HistoryLoaded / addLiveMessage）
            val hiddenUserIds = previous.hiddenUserIds + event.userId
            // 立刻移除 list 與 buffered 裡他的訊息：這個 frame 的目的就是移除畫面上的彈幕（server ws_protocol.go）
            // 沒有 list 時 result 不動：不能把 NotFound / Failed 清成 null
            val updated = if (displayedMessages != null) {
                val remaining = displayedMessages.filterNot { it.userId == event.userId }
                withTrimmedMessages(previous, remaining, previous.limit, previous.hasOlder)
            } else {
                previous
            }
            MessageUpdate(
                state = updated.copy(
                    hiddenUserIds = hiddenUserIds,
                    buffered = previous.buffered.filterNot { it.userId == event.userId },
                ),
                // 明寫移除：彈幕帶依名單移除他正在飛的、之後不再發射（不靠「list 少了一則」反推）
                effects = listOf(DanmakuEffect.RemoveUser(event.userId)),
            )
        }

        // 上限在 request 發出時就放寬：抓的期間來的新訊息若把最舊那則（游標）擠掉，回來的舊頁和 list 之間會少一則
        MessageEvent.OlderLoadStarted -> if (displayedMessages == null) {
            MessageUpdate(previous, emptyList())
        } else {
            val loading = previous.copy(olderLoadStatus = OlderLoadStatus.Loading)
            val newState = withTrimmedMessages(loading, displayedMessages, MAX_MESSAGES_WITH_OLDER, previous.hasOlder)
            MessageUpdate(newState, emptyList())
        }

        MessageEvent.OlderLoadFailed -> if (displayedMessages == null) {
            MessageUpdate(previous, emptyList())
        } else {
            val failed = previous.copy(olderLoadStatus = OlderLoadStatus.Failed)
            val newState = withTrimmedMessages(failed, displayedMessages, previous.limit, previous.hasOlder)
            MessageUpdate(newState, emptyList())
        }

        is MessageEvent.OlderLoaded -> addOlderMessages(
            previous.copy(olderLoadStatus = OlderLoadStatus.Idle),
            displayedMessages,
            event.messages,
            event.hasOlder
        )

        MessageEvent.ReturnedToNewest -> returnToNewest(
            previous.copy(olderLoadStatus = OlderLoadStatus.Idle),
            displayedMessages,
        )
    }
}

/**
 * 把一則即時訊息（自己送出成功的 Sent 或 WebSocket 收到的 Received）加進狀態。
 *
 * @param previous 上一次的狀態。
 * @param displayedMessages 目前畫面上的訊息；null = 還沒有 list。
 * @param message 這次加進來的訊息。
 * @return 新的狀態＋這則訊息的 effects。
 */
private fun addLiveMessage(
    previous: MessageListState,
    displayedMessages: List<Message>?,
    message: Message,
): MessageUpdate {
    // 加進來的訊息一律先過名單：server 沒有 unban frame（解除 ban 只是刪 role、不廣播），所以名單一直留到離開房間，
    // 不做「收到他的訊息就推論已解除 ban」這種隱含邏輯；代價：被解除 ban 的人新舊訊息都要重新進房才看得到；
    // 順便擋掉 ban 前一瞬間發出、廣播卻晚於 user_hidden 到的訊息
    return if (previous.hiddenUserIds.contains(message.userId)) {
        MessageUpdate(state = previous, effects = emptyList())
    } else if (displayedMessages == null) {
        // 畫面上還沒有 list（歷史還沒回來），先放 buffered：增量不能自己建出 list，看起來會像完整的；用 mergeMessages 去重
        val bufferedIds = mergeMessages(previous.buffered, incoming = listOf(message))
        MessageUpdate(state = previous.copy(buffered = bufferedIds), effects = emptyList())
    } else {
        val alreadyExist = displayedMessages.any { it.id == message.id }
        if (alreadyExist) {
            // 同 id 已在 list（自己的訊息經 POST 和 WS 各到一次）：不再發 Launch，每則只飛一次；
            // 保留先到的那份（displayedMessages），不用新來的覆蓋（兩份是同一則訊息）
            MessageUpdate(
                state = withTrimmedMessages(
                    previous,
                    displayedMessages,
                    previous.limit,
                    previous.hasOlder
                ),
                effects = emptyList(),
            )
        } else {
            // 有 list：直接加進去（mergeMessages 依 id 去重）
            val msg = mergeMessages(displayedMessages, listOf(message), limit = Int.MAX_VALUE)
            MessageUpdate(
                state = withTrimmedMessages(previous, msg, previous.limit, previous.hasOlder),
                // 只有真的新加進 list 的即時訊息才飛
                effects = listOf(DanmakuEffect.Launch(message = message)),
            )
        }
    }
}

/**
 * 把一份訊息放進狀態；超過 [limit] 則就丟掉最舊的。
 *
 * @param previous 上一次的狀態。
 * @param untrimmedMessages 要放進去的訊息，由舊到新；可能超過 [limit] 則。
 * @param limit list 最多保留幾則。
 * @param hasOlderBeforeTrim 丟掉之前，server 上有沒有比 [untrimmedMessages] 更舊的訊息。
 * @return 新的狀態：result 是 Loaded（帶 [previous] 的 olderLoadStatus），state 記著 limit 和 hasOlder。
 */
private fun withTrimmedMessages(
    previous: MessageListState,
    untrimmedMessages: List<Message>,
    limit: Int,
    hasOlderBeforeTrim: Boolean,
): MessageListState {
    // 這裡丟掉的訊息 server 上還有，所以有丟就一定還有更舊的
    val hasOlderAfterTrim = hasOlderBeforeTrim || untrimmedMessages.size > limit
    return previous.copy(
        result = RoomMessagesState.Loaded(
            messages = untrimmedMessages.takeLast(limit),
            // 滿到上限就不能再往上接：抓回來的舊頁會立刻被丟掉，然後一直重抓
            canLoadOlder = hasOlderAfterTrim && untrimmedMessages.size < MAX_MESSAGES_WITH_OLDER,
            olderLoadStatus = previous.olderLoadStatus,
        ),
        limit = limit,
        hasOlder = hasOlderAfterTrim,
    )
}

/**
 * 往上捲時，把剛拿到的更舊一頁接到畫面上的訊息前面。
 *
 * @param previous 上一次的狀態。
 * @param displayedMessages 現在畫面上的訊息；null = 畫面上還沒有訊息。
 * @param olderPage 剛從 server 拿到、還沒上畫面的那一頁。
 * @param hasOlderThanPage server 上有沒有比 [olderPage] 更舊的訊息。
 * @return 新的狀態＋effects（這個事件沒有 effects）。
 */
private fun addOlderMessages(
    previous: MessageListState,
    displayedMessages: List<Message>?,
    olderPage: List<Message>,
    hasOlderThanPage: Boolean,
): MessageUpdate {
    // 畫面上還沒有訊息，沒有東西可以接
    if (displayedMessages == null) {
        return MessageUpdate(state = previous, effects = emptyList())
    }
    // 舊的那一頁可能有被封鎖的人的訊息，不濾掉的話會重新出現在畫面上
    val visibleOlder = olderPage.filterNot { msg -> previous.hiddenUserIds.contains(msg.userId) }
    // 這裡不丟訊息（Int.MAX_VALUE），丟訊息只在 withTrimmedMessages 做
    val merged = mergeMessages(displayedMessages, visibleOlder, limit = Int.MAX_VALUE)
    val newState = withTrimmedMessages(
        previous = previous,
        untrimmedMessages = merged,
        // 上限放寬，不然剛接上的舊訊息會馬上被丟掉
        limit = MAX_MESSAGES_WITH_OLDER,
        hasOlderBeforeTrim = hasOlderThanPage,
    )
    return MessageUpdate(state = newState, effects = emptyList())
}

/**
 * 使用者回到最新一則時，把 list 改回一般的上限。
 *
 * @param previous 上一次的狀態。
 * @param displayedMessages 目前畫面上的訊息；null = 還沒有 list。
 * @return 新的狀態＋effects（這個事件沒有 effects）。
 */
private fun returnToNewest(
    previous: MessageListState,
    displayedMessages: List<Message>?,
): MessageUpdate {
    // 畫面上還沒有訊息，沒有東西可以丟
    if (displayedMessages == null) {
        return MessageUpdate(state = previous, effects = emptyList())
    }
    val newState = withTrimmedMessages(
        previous = previous,
        untrimmedMessages = displayedMessages,
        // 上限改回一般的 500，看舊訊息時多留的在這裡丟掉
        limit = MAX_MESSAGES,
        hasOlderBeforeTrim = previous.hasOlder,
    )
    return MessageUpdate(state = newState, effects = emptyList())
}
