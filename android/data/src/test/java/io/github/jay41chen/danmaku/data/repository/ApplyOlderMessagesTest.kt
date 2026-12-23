package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// 載入更舊訊息與回到最新一則的規格；applyMessageEvent 見 MessageListReducer.kt
class ApplyOlderMessagesTest {

    private fun msg(id: Long, userId: Long = 1) = Message(id, userId, "u", "m$id")

    private fun msgs(ids: LongRange, userId: Long = 1) = ids.map { msg(it, userId) }

    // server 的一頁：新的在前
    private fun olderLoaded(beforeId: Long, ids: LongRange, userId: Long = 1) =
        MessageEvent.OlderLoaded(beforeId, msgs(ids, userId).reversed(), hasOlder = true)

    private fun historyLoaded(ids: LongRange, hasOlder: Boolean = true) =
        MessageEvent.HistoryLoaded(msgs(ids).reversed(), hasOlder)

    private fun stateOf(
        ids: LongRange,
        limit: Int = MAX_MESSAGES,
        hasOlder: Boolean = true,
        hiddenUserIds: Set<Long> = emptySet(),
    ) = MessageListState(
        result = RoomMessagesState.Loaded(msgs(ids), canLoadOlder = hasOlder),
        hiddenUserIds = hiddenUserIds,
        buffered = emptyList(),
        limit = limit,
        hasOlder = hasOlder,
        oldestFetchedId = ids.firstOrNull(),
    )

    // 正在等起點那一頁的狀態；直接組出來，收到舊頁的規則不必透過 OlderRequested 測
    private fun waiting(state: MessageListState) = state.copy(
        result = loadedOf(state).copy(olderLoadStatus = OlderLoadStatus.Loading),
        limit = MAX_MESSAGES_WITH_OLDER,
        olderLoadStatus = OlderLoadStatus.Loading,
        awaitedBeforeId = state.oldestFetchedId,
    )

    // 等的那一頁回來了；page 是新的在前
    private fun applyPage(previous: MessageListState, page: List<Message>, hasOlder: Boolean = true) =
        apply(waiting(previous), MessageEvent.OlderLoaded(previous.oldestFetchedId!!, page, hasOlder))

    private fun applyPage(previous: MessageListState, ids: LongRange, hasOlder: Boolean = true) =
        applyPage(previous, msgs(ids).reversed(), hasOlder)

    private fun apply(previous: MessageListState, event: MessageEvent) =
        applyMessageEvent(previous, event, null).state

    private fun loadedOf(state: MessageListState) = state.result as RoomMessagesState.Loaded

    private fun idsOf(state: MessageListState) = loadedOf(state).messages.map { it.id }

    // state 的 hasOlder 和畫面上 Loaded 的 canLoadOlder 兩邊都要對（list 沒滿時兩者相同）
    private fun assertHasOlder(expected: Boolean, state: MessageListState) {
        assertEquals(expected, state.hasOlder)
        assertEquals(expected, loadedOf(state).canLoadOlder)
    }

    // 更舊的一頁接在下面，上限變成 2000
    @Test
    fun olderLoaded_addedBelowCurrentList() {
        val state = applyPage(stateOf(1001L..1500L), 901L..1000L)

        assertEquals((901L..1500L).toList(), idsOf(state))
        assertEquals(600, idsOf(state).size)
        assertEquals(MAX_MESSAGES_WITH_OLDER, state.limit)
    }

    // server 說沒有更舊的了
    @Test
    fun olderLoaded_eventHasNoOlder_isFalse() {
        val state = applyPage(stateOf(41L..140L), 1L..40L, hasOlder = false)

        assertEquals((1L..140L).toList(), idsOf(state))
        assertHasOlder(false, state)
    }

    // server 說還有更舊的
    @Test
    fun olderLoaded_eventHasOlder_isTrue() {
        val state = applyPage(stateOf(201L..300L, hasOlder = false), 101L..200L)

        assertEquals((101L..300L).toList(), idsOf(state))
        assertHasOlder(true, state)
    }

    // 濾掉這一頁裡被隱藏者的訊息，不影響 hasOlder
    @Test
    fun olderLoaded_hiddenUsersRemovedFromPage_keepsEventHasOlder() {
        val page = msgs(101L..150L, userId = 42) + msgs(151L..200L)
        val state = applyPage(
            stateOf(201L..300L, hasOlder = false, hiddenUserIds = setOf(42L)),
            page.reversed(),
        )

        assertEquals((151L..300L).toList(), idsOf(state))
        assertHasOlder(true, state)
    }

    // 被隱藏者的訊息不能因為載入舊頁而加回來
    @Test
    fun olderLoaded_hiddenUsersMessagesNotAdded() {
        val page = listOf(msg(3), msg(2, 42), msg(1))
        val state = applyPage(stateOf(4L..5L, hiddenUserIds = setOf(42L)), page)

        assertEquals(listOf(1L, 3L, 4L, 5L), idsOf(state))
        assertEquals(setOf(42L), state.hiddenUserIds)
    }

    // 和目前 list 重疊的訊息只留一份
    @Test
    fun olderLoaded_duplicateIds_keptOnce() {
        val state = applyPage(stateOf(5L..8L), 3L..6L)

        assertEquals((3L..8L).toList(), idsOf(state))
    }

    // 還沒有 list 時，舊頁不理它
    @Test
    fun olderLoaded_beforeAnyList_unchanged() {
        assertEquals(MessageListState.Initial, apply(MessageListState.Initial, olderLoaded(4, 1L..3L)))
    }

    // 舊訊息不發彈幕
    @Test
    fun olderLoaded_hasNoEffects() {
        val update = applyMessageEvent(waiting(stateOf(4L..5L)), olderLoaded(4, 1L..3L), null)

        assertEquals((1L..5L).toList(), idsOf(update.state))
        assertEquals(emptyList<DanmakuEffect>(), update.effects)
    }

    // 上限 2000 的期間來了新訊息，最舊的要留著
    @Test
    fun receivedAfterOlderLoaded_keepsOldest() {
        val older = applyPage(stateOf(1001L..1500L), 901L..1000L)

        val state = apply(older, MessageEvent.Received(msg(1501)))

        assertEquals((901L..1501L).toList(), idsOf(state))
    }

    // 上限 2000 的期間重抓歷史，已載入的舊訊息要留著
    @Test
    fun historyLoadedAfterOlderLoaded_keepsOlder() {
        val older = applyPage(stateOf(1001L..1500L), 901L..1000L)

        val state = apply(older, historyLoaded(1401L..1500L))

        assertEquals((901L..1500L).toList(), idsOf(state))
        assertEquals(MAX_MESSAGES_WITH_OLDER, state.limit)
    }

    // 歷史頁之前沒有更舊的：list 裡留著什麼都一樣是 false
    @Test
    fun historyLoaded_eventHasNoOlder_isFalse() {
        val start = stateOf(901L..1500L, limit = MAX_MESSAGES_WITH_OLDER)

        val state = apply(start, historyLoaded(1401L..1500L, hasOlder = false))

        assertHasOlder(false, state)
    }

    // list 留著比這一頁更舊的訊息：這一頁之前有沒有，跟 list 之前有沒有是兩回事，沿用原本的值
    @Test
    fun historyLoaded_eventHasOlder_listKeepsOlder_keepsPrevious() {
        val start = stateOf(901L..1500L, limit = MAX_MESSAGES_WITH_OLDER, hasOlder = false)

        val state = apply(start, historyLoaded(1401L..1500L, hasOlder = true))

        assertEquals((901L..1500L).toList(), idsOf(state))
        assertHasOlder(false, state)
    }

    // list 裡沒有比這一頁更舊的：照 server 說的，還有更舊的
    @Test
    fun historyLoaded_eventHasOlder_nothingOlderInList_isTrue() {
        val start = stateOf(LongRange.EMPTY, hasOlder = false)

        val state = apply(start, historyLoaded(1L..100L, hasOlder = true))

        assertEquals((1L..100L).toList(), idsOf(state))
        assertHasOlder(true, state)
    }

    // 回到最新一則：上限回到 500，立刻裁掉舊的
    @Test
    fun returnedToNewest_trimsToNewest500() {
        val start = stateOf(901L..1500L, limit = MAX_MESSAGES_WITH_OLDER)

        val state = apply(start, MessageEvent.ReturnedToNewest)

        assertEquals((1001L..1500L).toList(), idsOf(state))
        assertEquals(MAX_MESSAGES, state.limit)
    }

    // 裁掉了最舊的：又有更舊的可以載入
    @Test
    fun returnedToNewest_trimmed_hasOlderAgain() {
        val start = stateOf(901L..1500L, limit = MAX_MESSAGES_WITH_OLDER, hasOlder = false)

        val state = apply(start, MessageEvent.ReturnedToNewest)

        assertHasOlder(true, state)
    }

    // list 不到 500：什麼都沒丟，hasOlder 不變
    @Test
    fun returnedToNewest_shortList_dropsNothing() {
        val start = stateOf(1L..200L, limit = MAX_MESSAGES_WITH_OLDER, hasOlder = false)

        val state = apply(start, MessageEvent.ReturnedToNewest)

        assertEquals((1L..200L).toList(), idsOf(state))
        assertEquals(MAX_MESSAGES, state.limit)
        assertHasOlder(false, state)
    }

    // 即時訊息把最舊的擠掉：又有更舊的可以載入
    @Test
    fun receivedPushingOutOldest_hasOlderAgain() {
        val start = stateOf(1L..500L, hasOlder = false)

        val state = apply(start, MessageEvent.Received(msg(501)))

        assertEquals((2L..501L).toList(), idsOf(state))
        assertHasOlder(true, state)
    }

    private fun statusOf(state: MessageListState) = loadedOf(state).olderLoadStatus

    // 開始抓：Loading、上限放寬，list 不變
    @Test
    fun olderRequested_loadingAndLimitRaised() {
        val state = apply(stateOf(1001L..1500L), MessageEvent.OlderRequested)

        assertEquals(OlderLoadStatus.Loading, statusOf(state))
        assertEquals(MAX_MESSAGES_WITH_OLDER, state.limit)
        assertEquals((1001L..1500L).toList(), idsOf(state))
    }

    // 抓的期間來了新訊息：游標那則不能被擠掉，舊頁回來後中間沒有缺
    @Test
    fun receivedDuringOlderLoad_noGapAfterPageArrives() {
        val loading = apply(stateOf(1001L..1500L), MessageEvent.OlderRequested)
        val received = apply(loading, MessageEvent.Received(msg(1501)))

        val state = apply(received, olderLoaded(1001, 901L..1000L))

        assertEquals((901L..1501L).toList(), idsOf(state))
        assertEquals(OlderLoadStatus.Idle, statusOf(state))
    }

    @Test
    fun olderLoadFailed_statusFailed_listUntouched() {
        val loading = apply(stateOf(1001L..1500L), MessageEvent.OlderRequested)

        val state = apply(loading, MessageEvent.OlderLoadFailed(1001))

        assertEquals(OlderLoadStatus.Failed, statusOf(state))
        assertEquals((1001L..1500L).toList(), idsOf(state))
        assertHasOlder(true, state)
    }

    @Test
    fun returnedToNewest_statusIdle() {
        val loading = apply(stateOf(1001L..1500L), MessageEvent.OlderRequested)

        val state = apply(loading, MessageEvent.ReturnedToNewest)

        assertEquals(OlderLoadStatus.Idle, statusOf(state))
        assertEquals(MAX_MESSAGES, state.limit)
    }

    // 其他事件不動 olderLoadStatus
    @Test
    fun olderLoadStatus_survivesLiveHiddenAndRefetch() {
        val loading = apply(stateOf(1001L..1500L), MessageEvent.OlderRequested)

        listOf(
            MessageEvent.Received(msg(1501)),
            MessageEvent.Received(msg(1500)),
            MessageEvent.UserHidden(42),
            historyLoaded(1401L..1500L),
        ).forEach { event ->
            assertEquals("after $event", OlderLoadStatus.Loading, statusOf(apply(loading, event)))
        }
    }

    @Test
    fun olderRequestedAndFailed_beforeAnyList_unchanged() {
        assertEquals(MessageListState.Initial, apply(MessageListState.Initial, MessageEvent.OlderRequested))
        assertEquals(MessageListState.Initial, apply(MessageListState.Initial, MessageEvent.OlderLoadFailed(1)))
    }

    // list 滿到 MAX_MESSAGES_WITH_OLDER：server 還有，但不能再載入
    @Test
    fun atCap_cannotLoadOlder_butStateKeepsHasOlder() {
        val state = applyPage(stateOf(1001L..2900L), 901L..1000L)

        assertEquals(MAX_MESSAGES_WITH_OLDER, idsOf(state).size)
        assertEquals(false, loadedOf(state).canLoadOlder)
        assertEquals(true, state.hasOlder)
    }

    // ---- 要不要抓、從哪裡往前抓 ----

    private fun request(state: MessageListState) = applyMessageEvent(state, MessageEvent.OlderRequested, null)

    private fun applyAll(start: MessageListState, vararg events: MessageEvent) =
        events.fold(start) { state, event -> apply(state, event) }

    private fun assertNothingToFetch(state: MessageListState) {
        val update = request(state)

        assertEquals(state, update.state)
        assertNull(update.fetchBeforeId)
    }

    @Test
    fun olderRequested_idle_fetchesBeforeCursor() {
        val update = request(stateOf(901L..1000L))

        assertEquals(901L, update.fetchBeforeId)
        assertEquals(901L, update.state.awaitedBeforeId)
        assertEquals(OlderLoadStatus.Loading, update.state.olderLoadStatus)
        assertEquals(OlderLoadStatus.Loading, statusOf(update.state))
    }

    @Test
    fun olderRequested_failed_fetchesAgain() {
        val failed = applyAll(stateOf(901L..1000L), MessageEvent.OlderRequested, MessageEvent.OlderLoadFailed(901))
        assertEquals(OlderLoadStatus.Failed, statusOf(failed))

        val update = request(failed)

        assertEquals(901L, update.fetchBeforeId)
        assertEquals(OlderLoadStatus.Loading, statusOf(update.state))
    }

    @Test
    fun olderRequested_noList_nothingToFetch() {
        assertNothingToFetch(MessageListState.Initial)
        assertNothingToFetch(MessageListState(RoomMessagesState.NotFound, emptySet(), emptyList()))
    }

    @Test
    fun olderRequested_cannotLoadOlder_nothingToFetch() {
        assertNothingToFetch(stateOf(901L..1000L, hasOlder = false))
    }

    @Test
    fun olderRequested_noCursor_nothingToFetch() {
        assertNothingToFetch(stateOf(901L..1000L).copy(oldestFetchedId = null))
    }

    @Test
    fun olderRequested_alreadyLoading_nothingToFetch() {
        val loading = request(stateOf(901L..1000L))
        assertEquals(901L, loading.fetchBeforeId)

        assertNothingToFetch(loading.state)
    }

    @Test
    fun olderPageFullyFiltered_cursorStillMovesBack() {
        val state = applyAll(
            stateOf(901L..1000L, hiddenUserIds = setOf(2L)),
            MessageEvent.OlderRequested,
            olderLoaded(901, 801L..900L, userId = 2),
        )

        assertEquals((901L..1000L).toList(), idsOf(state))
        assertEquals(801L, request(state).fetchBeforeId)
    }

    @Test
    fun hiddenUsersMessagesRemoved_cursorUnchanged() {
        val state = apply(stateOf(901L..1000L), MessageEvent.UserHidden(1))

        assertEquals(901L, state.oldestFetchedId)
    }

    @Test
    fun trimmedByLiveMessage_cursorIsOldestKept() {
        val state = apply(stateOf(501L..1000L), MessageEvent.Received(msg(1001)))

        assertEquals(502L, state.oldestFetchedId)
    }

    @Test
    fun refetch_listKeepsOlderMessages_cursorKept() {
        val state = apply(stateOf(901L..1000L), historyLoaded(951L..1050L))

        assertEquals(901L, state.oldestFetchedId)
    }

    @Test
    fun returnedToNewest_fromFullList_canLoadOlderAgain() {
        val full = applyPage(stateOf(101L..2000L), 1L..100L)
        assertEquals(false, loadedOf(full).canLoadOlder)

        val state = apply(full, MessageEvent.ReturnedToNewest)

        assertEquals(true, loadedOf(state).canLoadOlder)
        assertEquals(1501L, state.oldestFetchedId)
    }

    @Test
    fun olderResultAfterReturnedToNewest_ignored() {
        val returned = apply(waiting(stateOf(901L..1000L)), MessageEvent.ReturnedToNewest)
        assertNull(returned.awaitedBeforeId)

        assertEquals(returned, apply(returned, olderLoaded(901, 801L..900L)))
        assertEquals(returned, apply(returned, MessageEvent.OlderLoadFailed(901)))
    }

    @Test
    fun olderResultForAnotherId_leavesLoading() {
        val loading = waiting(stateOf(901L..1000L))

        assertEquals(loading, apply(loading, olderLoaded(801, 701L..800L)))
        assertEquals(loading, apply(loading, MessageEvent.OlderLoadFailed(801)))
    }

    // 等的期間超過 2000 則、起點 901 被裁掉：那一頁丟掉、回 Idle。list 是滿的所以暫時不能再抓，有空位後從新起點抓
    @Test
    fun trimmedWhileWaiting_pageDroppedAndIdle_thenFetchFromNewCursor() {
        val state = applyAll(
            stateOf(901L..2899L, limit = MAX_MESSAGES_WITH_OLDER),
            MessageEvent.OlderRequested,
            MessageEvent.Received(msg(2900)),
            MessageEvent.Received(msg(2901)),
            olderLoaded(901, 801L..900L),
        )

        assertEquals((902L..2901L).toList(), idsOf(state))
        assertEquals(OlderLoadStatus.Idle, statusOf(state))
        assertNull(state.awaitedBeforeId)
        assertEquals(false, loadedOf(state).canLoadOlder)

        // 進來一則 9 號的訊息（再裁掉最舊的一則）後封鎖他，list 空出位置
        val withRoom = applyAll(state, MessageEvent.Received(msg(2902, userId = 9)), MessageEvent.UserHidden(9))

        assertEquals(903L, request(withRoom).fetchBeforeId)
    }

    // 901 的作者被封鎖後重抓：起點變 902；before=901 那一頁回來就丟掉，下一次從 902 抓
    @Test
    fun refetchAfterHiddenAuthorWhileWaiting_pageDroppedAndIdle_thenFetchFromNewCursor() {
        val start = stateOf(901L..1000L).let {
            it.copy(result = RoomMessagesState.Loaded(listOf(msg(901, userId = 2)) + msgs(902L..1000L)))
        }
        val state = applyAll(
            start,
            MessageEvent.OlderRequested,
            MessageEvent.UserHidden(2),
            historyLoaded(902L..1001L),
            olderLoaded(901, 801L..900L),
        )

        assertEquals((902L..1001L).toList(), idsOf(state))
        assertEquals(OlderLoadStatus.Idle, statusOf(state))
        assertNull(state.awaitedBeforeId)
        assertEquals(902L, request(state).fetchBeforeId)
    }

    // 等的期間 1 號被封鎖（list 清空），重抓回來的整頁也都是他的：起點移到那一頁最小的 id；失敗還是算 Failed
    @Test
    fun olderFailedAfterCursorMoved_isFailed() {
        val moved = applyAll(
            waiting(stateOf(901L..1000L)),
            MessageEvent.UserHidden(1),
            historyLoaded(1101L..1200L),
        )
        assertEquals(1101L, moved.oldestFetchedId)

        val failed = apply(moved, MessageEvent.OlderLoadFailed(901))

        assertEquals(OlderLoadStatus.Failed, statusOf(failed))
        assertNull(failed.awaitedBeforeId)
    }
}
