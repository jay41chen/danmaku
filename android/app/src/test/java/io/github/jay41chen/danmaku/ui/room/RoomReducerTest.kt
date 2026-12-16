package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.model.User
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

// reduceRoom 是純函式：不需要 coroutine 也不需要 fake
class RoomReducerTest {
    private val detail = RoomDetail(Room("a1", "聊天室"), "jay", Instant.parse("2026-12-04T01:02:03Z"))
    private val loaded = RoomContent.Loaded(detail, emptyList())

    private fun msg(id: Long, userId: Long = 7) = Message(id, userId, "u$userId", "m$id")

    // 可以送出的狀態：已載入、可發言、有內容
    private fun sendable(input: String = "hi") = RoomUiState(
        content = loaded,
        input = input,
        availability = SendAvailability.Allowed,
        selfId = 7,
    )

    private fun pending(key: String, status: PendingSendStatus) = PendingSend(key, "a1", "c-$key", 7, status)

    private fun reduce(state: RoomUiState, msg: RoomMsg) = reduceRoom(state, msg)

    // ---- InputChanged ----

    @Test
    fun inputChanged_setsInput() {
        val update = reduce(sendable("a"), RoomMsg.InputChanged("ab"))

        assertEquals(sendable("ab"), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // ---- SendRequested ----

    // 新行為：輸入框當下就清掉，並發出 SendMessage 命令（不再設 isSending）
    @Test
    fun sendRequested_sendable_clearsInputAndEmitsSendMessage() {
        val update = reduce(sendable("hi"), RoomMsg.SendRequested)

        assertEquals(sendable(""), update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.SendMessage("hi", 7)), update.commands)
    }

    // selfId 不知道（null）時不送：沒有帳號可以記在待送紀錄上
    @Test
    fun sendRequested_noSelfId_isNoOp() {
        val state = sendable("hi").copy(selfId = null)
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // 新行為：有 Sending 的待送紀錄時不能再送（取代舊的 isSending）
    @Test
    fun sendRequested_whilePendingSending_isNoOp() {
        val state = sendable("hi").copy(pendingSends = listOf(pending("k1", PendingSendStatus.Sending)))
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // Failed 的待送紀錄不擋送出
    @Test
    fun sendRequested_whilePendingFailed_stillSends() {
        val failed = pending("k1", PendingSendStatus.Failed(SendMessageResult.RoomNotFound))
        val update = reduce(sendable("hi").copy(pendingSends = listOf(failed)), RoomMsg.SendRequested)

        assertEquals(sendable("").copy(pendingSends = listOf(failed)), update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.SendMessage("hi", 7)), update.commands)
    }

    @Test
    fun sendRequested_blank_noCommands() {
        val state = sendable("   ")
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun sendRequested_overLimit_noCommands() {
        val state = sendable("😀".repeat(MAX_MESSAGE_CODE_POINTS + 1))
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun sendRequested_contentNotLoaded_noCommands() {
        val state = sendable("hi").copy(content = RoomContent.Loading)
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun sendRequested_loginRequired_noCommands() {
        val state = sendable("hi").copy(availability = SendAvailability.LoginRequired)
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // ---- PendingChanged / ResendRequested / DiscardRequested ----

    @Test
    fun pendingChanged_replacesPendingSends_keepsOtherFields() {
        val list = listOf(pending("k1", PendingSendStatus.Sending))
        val update = reduce(sendable("draft"), RoomMsg.PendingChanged(list))

        assertEquals(sendable("draft").copy(pendingSends = list), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun resendRequested_emitsResendPending_stateUnchanged() {
        val state = sendable("draft")
        val update = reduce(state, RoomMsg.ResendRequested("k1"))

        assertEquals(state, update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.ResendPending("k1")), update.commands)
    }

    @Test
    fun resendRequested_whileAnotherSending_isNoOp() {
        val state = sendable("draft").copy(
            pendingSends = listOf(
                pending("k1", PendingSendStatus.Sending),
                pending("k2", PendingSendStatus.Failed(SendMessageResult.RoomNotFound)),
            ),
        )
        val update = reduce(state, RoomMsg.ResendRequested("k2"))

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun discardRequested_emitsDiscardPending_stateUnchanged() {
        val state = sendable("draft")
        val update = reduce(state, RoomMsg.DiscardRequested("k1"))

        assertEquals(state, update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.DiscardPending("k1")), update.commands)
    }

    // ---- visiblePendingSends（待送列的隱藏規則）----

    @Test
    fun visiblePendingSends_hidesPendingWhoseKeyIsInLoadedMessages() {
        val delivered = msg(5).copy(idempotencyKey = "k1")
        val state = sendable().copy(
            content = RoomContent.Loaded(detail, listOf(msg(4), delivered)),
            pendingSends = listOf(
                pending("k1", PendingSendStatus.Sending),
                pending("k2", PendingSendStatus.Sending),
            ),
        )

        assertEquals(listOf("k2"), state.visiblePendingSends.map { it.key })
    }

    @Test
    fun visiblePendingSends_noMatchingKey_showsAllInOrder() {
        val state = sendable().copy(
            content = RoomContent.Loaded(detail, listOf(msg(4).copy(idempotencyKey = "other"), msg(5))),
            pendingSends = listOf(
                pending("k1", PendingSendStatus.Sending),
                pending("k2", PendingSendStatus.Failed(SendMessageResult.RoomNotFound)),
            ),
        )

        assertEquals(listOf("k1", "k2"), state.visiblePendingSends.map { it.key })
    }

    @Test
    fun visiblePendingSends_contentNotLoaded_showsAll() {
        val state = sendable().copy(
            content = RoomContent.Loading,
            pendingSends = listOf(pending("k1", PendingSendStatus.Sending)),
        )

        assertEquals(listOf("k1"), state.visiblePendingSends.map { it.key })
    }

    // 隱藏只影響顯示：被藏起來的 Sending 仍擋住再次送出
    @Test
    fun hiddenPendingSending_stillBlocksSendEnabled() {
        val state = sendable("hi").copy(
            content = RoomContent.Loaded(detail, listOf(msg(5).copy(idempotencyKey = "k1"))),
            pendingSends = listOf(pending("k1", PendingSendStatus.Sending)),
        )

        assertEquals(emptyList<PendingSend>(), state.visiblePendingSends)
        assertEquals(false, state.sendEnabled)
    }

    // ---- RetryRequested ----

    @Test
    fun retryRequested_onError_loadingAndReload() {
        val update = reduce(sendable("draft").copy(content = RoomContent.Error), RoomMsg.RetryRequested)

        assertEquals(sendable("draft").copy(content = RoomContent.Loading), update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.Reload), update.commands)
    }

    @Test
    fun retryRequested_onLoading_isNoOp() {
        val state = sendable().copy(content = RoomContent.Loading)
        val update = reduce(state, RoomMsg.RetryRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun retryRequested_onLoaded_noCommands() {
        val state = sendable()
        val update = reduce(state, RoomMsg.RetryRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun retryRequested_onNotFound_isNoOp() {
        val state = sendable().copy(content = RoomContent.NotFound)
        val update = reduce(state, RoomMsg.RetryRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // ---- ContentChanged / UserChanged ----

    @Test
    fun contentChanged_replacesContent() {
        val update = reduce(RoomUiState(), RoomMsg.ContentChanged(loaded))

        assertEquals(RoomUiState(content = loaded), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun contentChanged_keepsOtherFields() {
        val state = RoomUiState(
            content = RoomContent.Loading,
            input = "draft",
            pendingSends = listOf(pending("k1", PendingSendStatus.Sending)),
            launchQueue = listOf(QueuedDanmaku(msg(1), 100L)),
            danmakuHiddenUserIds = setOf(9L),
            availability = SendAvailability.Allowed,
            selfId = 7L,
        )
        val update = reduce(state, RoomMsg.ContentChanged(loaded))

        assertEquals(state.copy(content = loaded), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun userChanged_loaded_allowedWithSelfId() {
        val update = reduce(RoomUiState(), RoomMsg.UserChanged(CurrentUser.Loaded(User(7, "jay"))))

        assertEquals(SendAvailability.Allowed, update.state.availability)
        assertEquals(7L, update.state.selfId)
    }

    @Test
    fun userChanged_guest_loginRequiredNoSelfId() {
        val state = RoomUiState(availability = SendAvailability.Allowed, selfId = 7)
        val update = reduce(state, RoomMsg.UserChanged(CurrentUser.Guest))

        assertEquals(SendAvailability.LoginRequired, update.state.availability)
        assertEquals(null, update.state.selfId)
    }

    // ---- DanmakuEffects ----

    @Test
    fun danmakuEffects_launch_appendsWithAtMillis() {
        val state = RoomUiState(launchQueue = listOf(QueuedDanmaku(msg(1), 100L)))
        val update = reduce(state, RoomMsg.DanmakuEffects(listOf(DanmakuEffect.Launch(msg(2))), 500L))

        assertEquals(listOf(QueuedDanmaku(msg(1), 100L), QueuedDanmaku(msg(2), 500L)), update.state.launchQueue)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun danmakuEffects_launchThenRemoveUser_queueEmptyAndHidden() {
        val effects = listOf(DanmakuEffect.Launch(msg(2, userId = 5)), DanmakuEffect.RemoveUser(5))
        val update = reduce(RoomUiState(), RoomMsg.DanmakuEffects(effects, 500L))

        assertEquals(emptyList<QueuedDanmaku>(), update.state.launchQueue)
        assertEquals(setOf(5L), update.state.danmakuHiddenUserIds)
    }

    // Launch 不檢查隱藏名單：順序反過來時，後面的 Launch 照樣進佇列
    @Test
    fun danmakuEffects_removeUserThenLaunch_queueKeepsLaunchAndHidden() {
        val effects = listOf(DanmakuEffect.RemoveUser(5), DanmakuEffect.Launch(msg(3, userId = 5)))
        val update = reduce(RoomUiState(), RoomMsg.DanmakuEffects(effects, 500L))

        assertEquals(listOf(QueuedDanmaku(msg(3, userId = 5), 500L)), update.state.launchQueue)
        assertEquals(setOf(5L), update.state.danmakuHiddenUserIds)
    }

    @Test
    fun danmakuEffects_removeUser_keepsOtherUsersItems() {
        val state = RoomUiState(
            launchQueue = listOf(
                QueuedDanmaku(msg(1, userId = 5), 100L),
                QueuedDanmaku(msg(2, userId = 6), 100L),
            ),
            danmakuHiddenUserIds = setOf(9L),
        )
        val update = reduce(state, RoomMsg.DanmakuEffects(listOf(DanmakuEffect.RemoveUser(5)), 500L))

        assertEquals(listOf(QueuedDanmaku(msg(2, userId = 6), 100L)), update.state.launchQueue)
        assertEquals(setOf(9L, 5L), update.state.danmakuHiddenUserIds)
    }

    // ---- Launched ----

    @Test
    fun launched_knownId_removesItem() {
        val state = RoomUiState(launchQueue = listOf(QueuedDanmaku(msg(1), 100L), QueuedDanmaku(msg(2), 100L)))
        val update = reduce(state, RoomMsg.Launched(1))

        assertEquals(listOf(QueuedDanmaku(msg(2), 100L)), update.state.launchQueue)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun launched_unknownId_unchanged() {
        val state = RoomUiState(launchQueue = listOf(QueuedDanmaku(msg(1), 100L)))
        val update = reduce(state, RoomMsg.Launched(99))

        assertEquals(state, update.state)
    }
}
