package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// applyMessageEvent 的規格見 MessageListReducer.kt
class ApplyMessageEventTest {

    private fun msg(id: Long, content: String = "m$id") = Message(id, 1, "u", content)

    private fun success(vararg ids: Long) = RoomMessagesResult.Success(ids.map { msg(it) })

    private fun loaded(vararg ids: Long) = MessageEvent.HistoryLoaded(ids.map { msg(it) })

    private fun failed(result: RoomMessagesResult) = MessageEvent.HistoryFailed(result)

    // 規則：歷史回來時 list 依 id 由小到大排序
    @Test
    fun nullState_historySuccess_isSortedAscending() {
        assertEquals(success(1, 2, 3), applyMessageEvent(null, loaded(3, 1, 2)))
    }

    // 規則：還沒有 list 時，歷史 NotFound 就是 NotFound
    @Test
    fun nullState_historyNotFound_isNotFound() {
        assertEquals(RoomMessagesResult.NotFound, applyMessageEvent(null, failed(RoomMessagesResult.NotFound)))
    }

    // 規則：還沒有 list 時，歷史 Failure 就是該 Failure
    @Test
    fun nullState_historyFailure_isThatFailure() {
        val failure = RoomMessagesResult.Failure(ApiError.NetworkError)
        assertEquals(failure, applyMessageEvent(null, failed(failure)))
    }

    // 規則：同 id 以新來的為準，其餘合併後排序
    @Test
    fun success_historySuccess_mergesIncomingWins() {
        val state = success(1, 2)
        val incoming = RoomMessagesResult.Success(listOf(msg(2, "new"), msg(3)))

        assertEquals(
            RoomMessagesResult.Success(listOf(msg(1), msg(2, "new"), msg(3))),
            applyMessageEvent(state, MessageEvent.HistoryLoaded(incoming.messages)),
        )
    }

    // 規則：已顯示 list 時，refetch 回 NotFound 不能洗掉 list
    @Test
    fun success_historyNotFound_unchanged() {
        assertEquals(success(1), applyMessageEvent(success(1), failed(RoomMessagesResult.NotFound)))
    }

    // 規則：已顯示 list 時，refetch 回 Failure 不能洗掉 list
    @Test
    fun success_historyFailure_unchanged() {
        val failure = RoomMessagesResult.Failure(ApiError.NetworkError)
        assertEquals(success(1), applyMessageEvent(success(1), failed(failure)))
    }

    // 規則：先前失敗、之後歷史成功，就變成 Success
    @Test
    fun failure_historySuccess_becomesSuccess() {
        val state = RoomMessagesResult.Failure(ApiError.NetworkError)
        assertEquals(success(1), applyMessageEvent(state, loaded(1)))
    }

    // 規則：Success 時收到 Sent，把新訊息併進 list
    @Test
    fun success_sent_appendsMessage() {
        assertEquals(success(1, 2), applyMessageEvent(success(1), MessageEvent.Sent("p1", msg(2))))
    }

    // 規則：Sent 的 id 已在 list 裡就去重
    @Test
    fun success_sentSameId_deduped() {
        val result = applyMessageEvent(success(1, 2), MessageEvent.Sent("p1", msg(2)))

        assertEquals(success(1, 2), result)
        assertEquals(2, (result as RoomMessagesResult.Success).messages.size)
    }

    // 規則：歷史還沒回來（null）時收到 Sent 不變，仍是 null
    @Test
    fun nullState_sent_staysNull() {
        assertNull(applyMessageEvent(null, MessageEvent.Sent("p1", msg(1))))
    }

    // 規則：NotFound 時收到 Sent 不變
    @Test
    fun notFound_sent_unchanged() {
        assertEquals(
            RoomMessagesResult.NotFound,
            applyMessageEvent(RoomMessagesResult.NotFound, MessageEvent.Sent("p1", msg(1))),
        )
    }

    // 規則：有 list 但是空的（Success([])，例如還沒人說話的房間）也算「畫面上有 list」，失敗要忽略，不能變成錯誤頁
    @Test
    fun emptySuccess_historyFailed_unchanged() {
        assertEquals(
            RoomMessagesResult.Success(emptyList()),
            applyMessageEvent(RoomMessagesResult.Success(emptyList()), MessageEvent.HistoryFailed(RoomMessagesResult.Failure(ApiError.NetworkError))),
        )
    }

    // --- Received（WebSocket 收到的訊息）---

    private fun msgBy(id: Long, userId: Long?) = Message(id, userId, "u", "m$id")

    // 規則：有 list 時，Received 併進去並依 id 排序
    @Test
    fun success_received_mergedAndSorted() {
        assertEquals(success(1, 2, 3), applyMessageEvent(success(1, 3), MessageEvent.Received(msg(2))))
    }

    // 規則：Received 的 id 已在 list 裡就去重
    @Test
    fun success_receivedSameId_deduped() {
        val result = applyMessageEvent(success(1, 2), MessageEvent.Received(msg(2)))

        assertEquals(success(1, 2), result)
        assertEquals(2, (result as RoomMessagesResult.Success).messages.size)
    }

    // 規則：沒有 list（null / NotFound / Failure）時收到 Received 不變
    @Test
    fun noList_received_returnsPrevious() {
        assertNull(applyMessageEvent(null, MessageEvent.Received(msg(1))))
        assertEquals(
            RoomMessagesResult.NotFound,
            applyMessageEvent(RoomMessagesResult.NotFound, MessageEvent.Received(msg(1))),
        )
        val failure = RoomMessagesResult.Failure(ApiError.NetworkError)
        assertEquals(failure, applyMessageEvent(failure, MessageEvent.Received(msg(1))))
    }

    // --- UserHidden（使用者被封鎖）---

    // 規則：有 list 時只移除該使用者的訊息；其他人與 userId 為 null 的（訪客）訊息保留
    @Test
    fun success_userHidden_removesOnlyThatUsersMessages() {
        val state = RoomMessagesResult.Success(listOf(msgBy(1, 7), msgBy(2, 8), msgBy(3, null), msgBy(4, 7)))

        assertEquals(
            RoomMessagesResult.Success(listOf(msgBy(2, 8), msgBy(3, null))),
            applyMessageEvent(state, MessageEvent.UserHidden(7)),
        )
    }

    // 規則：該使用者沒有訊息時，list 不變
    @Test
    fun success_userHiddenWithNoMessages_sameList() {
        val state = RoomMessagesResult.Success(listOf(msgBy(1, 8), msgBy(2, null)))

        assertEquals(state, applyMessageEvent(state, MessageEvent.UserHidden(7)))
    }

    // 規則：沒有 list（null / NotFound / Failure）時收到 UserHidden 不變
    @Test
    fun noList_userHidden_returnsPrevious() {
        assertNull(applyMessageEvent(null, MessageEvent.UserHidden(7)))
        assertEquals(
            RoomMessagesResult.NotFound,
            applyMessageEvent(RoomMessagesResult.NotFound, MessageEvent.UserHidden(7)),
        )
        val failure = RoomMessagesResult.Failure(ApiError.NetworkError)
        assertEquals(failure, applyMessageEvent(failure, MessageEvent.UserHidden(7)))
    }
}
