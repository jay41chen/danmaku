package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// applyMessageEvent 的規格見 MessageListReducer.kt
class ApplyMessageEventTest {

    private fun msg(id: Long, content: String = "m$id") = Message(id, 1, "u", content)

    private fun loaded(vararg ids: Long) = RoomMessagesState.Loaded(ids.map { msg(it) })

    private fun historyLoaded(vararg ids: Long) = MessageEvent.HistoryLoaded(ids.map { msg(it) }, hasOlder = true)

    private fun failed(result: RoomMessagesState) = MessageEvent.HistoryFailed(result)

    // 套用事件後只看新狀態（不看 effects；effects 的規則在檔案最後的 effects 區段測）
    private fun applyState(previous: MessageListState, event: MessageEvent, selfId: Long?): MessageListState =
        applyMessageEvent(previous, event, selfId).state

    // 只有 result 的狀態（hidden、buffered 都是空的）
    private fun stateOf(result: RoomMessagesState?) = MessageListState(result, emptySet(), emptyList())

    // 套用事件後只看畫面上的結果；previous 只給 result 時，hidden / buffered 都是空的
    private fun applyResult(previous: RoomMessagesState?, event: MessageEvent): RoomMessagesState? =
        applyState(stateOf(previous), event, null).result

    // 依序套用多個事件，回傳最後的狀態
    private fun applyAll(start: MessageListState, vararg events: MessageEvent): MessageListState =
        events.fold(start) { state, event -> applyState(state, event, null) }

    // 只看 list，不看 effects
    private fun messagesOf(result: RoomMessagesState?) = (result as RoomMessagesState.Loaded).messages

    // 規則：歷史回來時 list 依 id 由小到大排序
    @Test
    fun nullState_historySuccess_isSortedAscending() {
        assertEquals(loaded(1, 2, 3), applyResult(null, historyLoaded(3, 1, 2)))
    }

    // 規則：還沒有 list 時，歷史 NotFound 就是 NotFound
    @Test
    fun nullState_historyNotFound_isNotFound() {
        assertEquals(RoomMessagesState.NotFound, applyResult(null, failed(RoomMessagesState.NotFound)))
    }

    // 規則：還沒有 list 時，歷史 Failed 就是該 Failed
    @Test
    fun nullState_historyFailure_isThatFailed() {
        val failure = RoomMessagesState.Failed(ApiError.NetworkError)
        assertEquals(failure, applyResult(null, failed(failure)))
    }

    // 規則：同 id 以新來的為準，其餘合併後排序
    @Test
    fun loaded_historySuccess_mergesIncomingWins() {
        val state = loaded(1, 2)
        val incoming = RoomMessagesState.Loaded(listOf(msg(2, "new"), msg(3)))

        assertEquals(
            RoomMessagesState.Loaded(listOf(msg(1), msg(2, "new"), msg(3))),
            applyResult(state, MessageEvent.HistoryLoaded(incoming.messages, hasOlder = true)),
        )
    }

    // 規則：已顯示 list 時，refetch 回 NotFound 不能洗掉 list
    @Test
    fun loaded_historyNotFound_unchanged() {
        assertEquals(loaded(1), applyResult(loaded(1), failed(RoomMessagesState.NotFound)))
    }

    // 規則：已顯示 list 時，refetch 回 Failed 不能洗掉 list
    @Test
    fun loaded_historyFailure_unchanged() {
        val failure = RoomMessagesState.Failed(ApiError.NetworkError)
        assertEquals(loaded(1), applyResult(loaded(1), failed(failure)))
    }

    // 規則：先前失敗、之後歷史成功，就變成 Loaded
    @Test
    fun failed_historySuccess_becomesLoaded() {
        val state = RoomMessagesState.Failed(ApiError.NetworkError)
        assertEquals(loaded(1), applyResult(state, historyLoaded(1)))
    }

    // 規則：Loaded 時收到 Sent，把新訊息併進 list
    @Test
    fun loaded_sent_appendsMessage() {
        assertEquals(loaded(1, 2).messages, messagesOf(applyResult(loaded(1), MessageEvent.Sent("p1", msg(2)))))
    }

    // 規則：Sent 的 id 已在 list 裡就去重
    @Test
    fun loaded_sentSameId_deduped() {
        val result = applyResult(loaded(1, 2), MessageEvent.Sent("p1", msg(2)))

        assertEquals(loaded(1, 2), result)
        assertEquals(2, (result as RoomMessagesState.Loaded).messages.size)
    }

    // 規則：歷史還沒回來（null）時收到 Sent 不變，仍是 null
    @Test
    fun nullState_sent_staysNull() {
        assertNull(applyResult(null, MessageEvent.Sent("p1", msg(1))))
    }

    // 規則：NotFound 時收到 Sent 不變
    @Test
    fun notFound_sent_unchanged() {
        assertEquals(
            RoomMessagesState.NotFound,
            applyResult(RoomMessagesState.NotFound, MessageEvent.Sent("p1", msg(1))),
        )
    }

    // 規則：有 list 但是空的（Loaded([])，例如還沒人說話的房間）也算「畫面上有 list」，失敗要忽略，不能變成錯誤頁
    @Test
    fun emptyLoaded_historyFailed_unchanged() {
        assertEquals(
            RoomMessagesState.Loaded(emptyList()),
            applyResult(RoomMessagesState.Loaded(emptyList()), MessageEvent.HistoryFailed(RoomMessagesState.Failed(ApiError.NetworkError))),
        )
    }

    // --- Received（WebSocket 收到的訊息）---

    private fun msgBy(id: Long, userId: Long?) = Message(id, userId, "u", "m$id")

    // 規則：有 list 時，Received 併進去並依 id 排序
    @Test
    fun loaded_received_mergedAndSorted() {
        assertEquals(loaded(1, 2, 3).messages, messagesOf(applyResult(loaded(1, 3), MessageEvent.Received(msg(2)))))
    }

    // 規則：Received 的 id 已在 list 裡就去重
    @Test
    fun loaded_receivedSameId_deduped() {
        val result = applyResult(loaded(1, 2), MessageEvent.Received(msg(2)))

        assertEquals(loaded(1, 2), result)
        assertEquals(2, (result as RoomMessagesState.Loaded).messages.size)
    }

    // 規則：沒有 list（null / NotFound / Failed）時收到 Received 不變
    @Test
    fun noList_received_returnsPrevious() {
        assertNull(applyResult(null, MessageEvent.Received(msg(1))))
        assertEquals(
            RoomMessagesState.NotFound,
            applyResult(RoomMessagesState.NotFound, MessageEvent.Received(msg(1))),
        )
        val failure = RoomMessagesState.Failed(ApiError.NetworkError)
        assertEquals(failure, applyResult(failure, MessageEvent.Received(msg(1))))
    }

    // --- UserHidden（使用者被封鎖）---

    // 規則：有 list 時只移除該使用者的訊息；其他人與 userId 為 null 的（訪客）訊息保留
    @Test
    fun loaded_userHidden_removesOnlyThatUsersMessages() {
        val state = RoomMessagesState.Loaded(listOf(msgBy(1, 7), msgBy(2, 8), msgBy(3, null), msgBy(4, 7)))

        assertEquals(
            RoomMessagesState.Loaded(listOf(msgBy(2, 8), msgBy(3, null))),
            applyResult(state, MessageEvent.UserHidden(7)),
        )
    }

    // 規則：該使用者沒有訊息時，list 不變
    @Test
    fun loaded_userHiddenWithNoMessages_sameList() {
        val state = RoomMessagesState.Loaded(listOf(msgBy(1, 8), msgBy(2, null)))

        assertEquals(state, applyResult(state, MessageEvent.UserHidden(7)))
    }

    // 規則：沒有 list（null / NotFound / Failed）時收到 UserHidden 不變
    @Test
    fun noList_userHidden_returnsPrevious() {
        assertNull(applyResult(null, MessageEvent.UserHidden(7)))
        assertEquals(
            RoomMessagesState.NotFound,
            applyResult(RoomMessagesState.NotFound, MessageEvent.UserHidden(7)),
        )
        val failure = RoomMessagesState.Failed(ApiError.NetworkError)
        assertEquals(failure, applyResult(failure, MessageEvent.UserHidden(7)))
    }

    // --- B3b-1：順序無關（hiddenUserIds / buffered）---

    private fun msgOf(id: Long, userId: Long?) = Message(id, userId, "u", "m$id")

    private fun historyLoadedBy(vararg pairs: Pair<Long, Long?>) =
        MessageEvent.HistoryLoaded(pairs.map { (id, userId) -> msgOf(id, userId) }, hasOlder = true)

    private fun loadedBy(vararg pairs: Pair<Long, Long?>) =
        RoomMessagesState.Loaded(pairs.map { (id, userId) -> msgOf(id, userId) })

    // a. 先被隱藏、之後才回來的歷史要把該使用者的訊息濾掉
    @Test
    fun userHiddenThenHistoryLoaded_excludesHiddenUsersMessages() {
        val state = applyAll(
            MessageListState.Initial,
            MessageEvent.UserHidden(42),
            historyLoadedBy(1L to 7L, 2L to 42L, 3L to 42L),
        )

        assertEquals(loadedBy(1L to 7L), state.result)
        assertEquals(setOf(42L), state.hiddenUserIds)
    }

    // b. 還沒有 list 時 Received 放進 buffered，result 不變；歷史回來時併進去並清空 buffered
    @Test
    fun receivedBeforeList_goesToBuffered_thenMergedOnHistory() {
        val afterReceived = applyState(MessageListState.Initial, MessageEvent.Received(msg(5)), null)

        assertNull(afterReceived.result)
        assertEquals(listOf(msg(5)), afterReceived.buffered)

        val afterHistory = applyState(afterReceived, historyLoaded(1), null)

        assertEquals(loaded(1, 5), afterHistory.result)
        assertEquals(emptyList<Message>(), afterHistory.buffered)
    }

    // c. 同 b，但來源是 Sent
    @Test
    fun sentBeforeList_goesToBuffered_thenMergedOnHistory() {
        val afterSent = applyState(MessageListState.Initial, MessageEvent.Sent("p1", msg(5)), null)

        assertNull(afterSent.result)
        assertEquals(listOf(msg(5)), afterSent.buffered)

        val afterHistory = applyState(afterSent, historyLoaded(1), null)

        assertEquals(loaded(1, 5), afterHistory.result)
        assertEquals(emptyList<Message>(), afterHistory.buffered)
    }

    // d. UserHidden 也要把 buffered 裡該使用者的訊息拿掉
    @Test
    fun userHidden_removesHiddenUsersMessagesFromBuffered() {
        val state = applyAll(
            MessageListState.Initial,
            MessageEvent.Received(msgOf(5, 42)),
            MessageEvent.Received(msgOf(6, 7)),
            MessageEvent.UserHidden(42),
        )

        assertNull(state.result)
        assertEquals(listOf(msgOf(6, 7)), state.buffered)
    }

    // e. server 沒有 unban frame，使用者只會在離開房間時從名單清掉，所以被隱藏的人之後的廣播訊息也不會因此解除隱藏；
    //    加進 list 的訊息（Received、歷史）一律先過 hiddenUserIds 濾掉
    @Test
    fun receivedFromHiddenUser_filteredAndStaysHidden() {
        val start = MessageListState(loadedBy(1L to 9L), setOf(42L), emptyList())

        val afterReceived = applyState(start, MessageEvent.Received(msgOf(6, 42)), null)

        assertEquals(loadedBy(1L to 9L), afterReceived.result)
        assertEquals(setOf(42L), afterReceived.hiddenUserIds)

        val afterHistory = applyState(afterReceived, historyLoadedBy(2L to 42L, 3L to 9L), null)

        assertEquals(loadedBy(1L to 9L, 3L to 9L), afterHistory.result)
        assertEquals(setOf(42L), afterHistory.hiddenUserIds)
    }

    // f. 歷史失敗時 buffered 保留；之後歷史成功再併進去
    @Test
    fun historyFailedWithNoList_keepsBuffered_thenHistoryMerges() {
        val afterFailed = applyAll(
            MessageListState.Initial,
            MessageEvent.Received(msg(5)),
            failed(RoomMessagesState.Failed(ApiError.NetworkError)),
        )

        assertEquals(RoomMessagesState.Failed(ApiError.NetworkError), afterFailed.result)
        assertEquals(listOf(msg(5)), afterFailed.buffered)

        val afterHistory = applyState(afterFailed, historyLoaded(1), null)

        assertEquals(loaded(1, 5), afterHistory.result)
        assertEquals(emptyList<Message>(), afterHistory.buffered)
    }

    // g. 歷史和 UserHidden 不管誰先到，result 都一樣
    @Test
    fun historyAndUserHidden_sameResultInAnyOrder() {
        val history = historyLoadedBy(1L to 7L, 2L to 42L)
        val hidden = MessageEvent.UserHidden(42)

        val historyFirst = applyAll(MessageListState.Initial, history, hidden)
        val hiddenFirst = applyAll(MessageListState.Initial, hidden, history)

        assertEquals(loadedBy(1L to 7L), historyFirst.result)
        assertEquals(historyFirst.result, hiddenFirst.result)
    }

    // h. buffered 裡同 id 只留一份
    @Test
    fun bufferedDuplicateId_keptOnce() {
        val state = applyAll(
            MessageListState.Initial,
            MessageEvent.Received(msg(5)),
            MessageEvent.Sent("p1", msg(5)),
        )

        assertEquals(listOf(msg(5)), state.buffered)
    }

    // i. 結果是 NotFound 時收到 UserHidden：result 不變，但 hidden 要記住
    @Test
    fun notFound_userHidden_resultUnchangedButHiddenRecorded() {
        val state = applyState(stateOf(RoomMessagesState.NotFound), MessageEvent.UserHidden(42), null)

        assertEquals(RoomMessagesState.NotFound, state.result)
        assertEquals(setOf(42L), state.hiddenUserIds)
    }

    // 規則：漏掉 user_hidden 時，重抓的歷史範圍內缺席的訊息會被移除；不推論作者被隱藏
    @Test
    fun historyLoaded_missedUserHidden_repairedByRefetch() {
        val start = stateOf(loadedBy(1L to 7L, 2L to 42L, 3L to 7L))

        val state = applyState(start, historyLoadedBy(3L to 7L, 1L to 7L), 99L)

        assertEquals(loadedBy(1L to 7L, 3L to 7L), state.result)
        assertEquals(emptySet<Long>(), state.hiddenUserIds)
    }

    // 規則：buffered 不經過範圍移除，範圍內的 buffered 訊息要保留
    @Test
    fun historyLoaded_bufferedInsideRange_isKept() {
        val afterReceived = applyState(
            MessageListState.Initial,
            MessageEvent.Received(msgOf(5, 7)),
            99L,
        )

        val state = applyState(afterReceived, historyLoadedBy(6L to 7L, 4L to 7L, 3L to 7L), 99L)

        assertEquals(loadedBy(3L to 7L, 4L to 7L, 5L to 7L, 6L to 7L), state.result)
    }

    // --- effects（這一個事件要對彈幕做的事；只屬於這一個事件，不存在 state 裡）---

    private fun effectsOf(previous: MessageListState, event: MessageEvent) =
        applyMessageEvent(previous, event, null).effects

    @Test
    fun effects_receivedNewId_isLaunch() {
        val effects = effectsOf(stateOf(loaded(41)), MessageEvent.Received(msg(42)))

        assertEquals(listOf<DanmakuEffect>(DanmakuEffect.Launch(msg(42))), effects)
    }

    @Test
    fun effects_sentNewId_isLaunch() {
        val effects = effectsOf(stateOf(loaded(41)), MessageEvent.Sent("p1", msg(42)))

        assertEquals(listOf<DanmakuEffect>(DanmakuEffect.Launch(msg(42))), effects)
    }

    // 自己的訊息 WS 與 POST 各到一次：第二次 id 已在 list，不能再飛
    @Test
    fun effects_receivedThenSentSameId_secondIsEmpty() {
        val first = applyMessageEvent(stateOf(loaded(41)), MessageEvent.Received(msg(42)), null)
        val second = applyMessageEvent(first.state, MessageEvent.Sent("p1", msg(42)), null)

        assertEquals(listOf<DanmakuEffect>(DanmakuEffect.Launch(msg(42))), first.effects)
        assertEquals(emptyList<DanmakuEffect>(), second.effects)
    }

    @Test
    fun effects_receivedDuplicateId_isEmpty() {
        val effects = effectsOf(stateOf(loaded(41, 42)), MessageEvent.Received(msg(42)))

        assertEquals(emptyList<DanmakuEffect>(), effects)
    }

    @Test
    fun effects_hiddenUsersReceived_isEmpty() {
        val start = MessageListState(loaded(41, 42), hiddenUserIds = setOf(99L), buffered = emptyList())

        val effects = effectsOf(start, MessageEvent.Received(Message(43, 99, "u", "m43")))

        assertEquals(emptyList<DanmakuEffect>(), effects)
    }

    @Test
    fun effects_historyFailedWithList_isEmpty() {
        val effects = effectsOf(stateOf(loaded(41, 42)), failed(RoomMessagesState.Failed(ApiError.NetworkError)))

        assertEquals(emptyList<DanmakuEffect>(), effects)
    }

    // buffered 裡的訊息是歷史回來前到的，不飛
    @Test
    fun effects_historyLoadedFlushingBuffered_isEmpty() {
        val afterReceived = applyState(MessageListState.Initial, MessageEvent.Received(msg(5)), null)

        val effects = effectsOf(afterReceived, historyLoaded(1))

        assertEquals(emptyList<DanmakuEffect>(), effects)
    }

    @Test
    fun effects_userHidden_isRemoveUser() {
        val effects = effectsOf(stateOf(loaded(41, 42)), MessageEvent.UserHidden(7))

        assertEquals(listOf<DanmakuEffect>(DanmakuEffect.RemoveUser(7)), effects)
    }

    // effects 不放進 state：回傳的 state 裡的 Loaded 不帶 effects
    @Test
    fun state_neverContainsEffects() {
        val state = applyState(stateOf(loaded(41)), MessageEvent.Received(msg(42)), null)

        assertEquals(emptyList<DanmakuEffect>(), (state.result as RoomMessagesState.Loaded).effects)
    }
}
