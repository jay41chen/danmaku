package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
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
    )

    private fun reduce(state: RoomUiState, msg: RoomMsg) = reduceRoom(state, msg)

    // ---- InputChanged ----

    @Test
    fun inputChanged_setsInput_clearsSendError() {
        val error = SendMessageResult.RateLimited(3)
        val update = reduce(sendable("a").copy(sendError = error), RoomMsg.InputChanged("ab"))

        assertEquals(sendable("ab"), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    // ---- SendRequested ----

    @Test
    fun sendRequested_sendable_setsSendingAndEmitsSendMessage() {
        val update = reduce(sendable("hi").copy(sendError = SendMessageResult.RoomNotFound), RoomMsg.SendRequested)

        assertEquals(sendable("hi").copy(isSending = true, sendError = null), update.state)
        assertEquals(listOf<RoomCommand>(RoomCommand.SendMessage("hi")), update.commands)
    }

    @Test
    fun sendRequested_whileSending_isNoOp() {
        val state = sendable("hi").copy(isSending = true)
        val update = reduce(state, RoomMsg.SendRequested)

        assertEquals(state, update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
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

    // ---- SendFinished ----

    @Test
    fun sendFinished_success_clearsInputAndSending() {
        val state = sendable("hi").copy(isSending = true)
        val update = reduce(state, RoomMsg.SendFinished(SendMessageResult.Success(msg(1))))

        assertEquals(sendable("").copy(isSending = false), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
    }

    @Test
    fun sendFinished_error_setsSendErrorKeepsInput() {
        val error = SendMessageResult.Failure(ApiError.NetworkError)
        val state = sendable("hi").copy(isSending = true)
        val update = reduce(state, RoomMsg.SendFinished(error))

        assertEquals(sendable("hi").copy(isSending = false, sendError = error), update.state)
        assertEquals(emptyList<RoomCommand>(), update.commands)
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
            isSending = true,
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
