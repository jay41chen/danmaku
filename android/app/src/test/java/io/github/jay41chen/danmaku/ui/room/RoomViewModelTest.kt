package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.FakeMessageRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.FakeUserRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class RoomViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val roomRepo = FakeRoomRepository()
    private val messageRepo = FakeMessageRepository()
    private val userRepo = FakeUserRepository()
    private val detail = RoomDetail(Room("a1", "聊天室"), "jay", Instant.parse("2026-12-04T01:02:03Z"))
    private val user = User(7, "jay")

    // repository 已經排好（依 id 由小到大）的 list；排序是 repository 的工作，ViewModel 原樣顯示
    private val ascending = listOf(msg(1), msg(2), msg(3))

    private fun msg(id: Long, content: String = "m$id") = Message(id, 7, "jay", content)

    // 固定的時間，Launch 蓋的時間戳就是這個值
    private val fixedMillis = 1_700_000_000_000L
    private val clock: Clock = Clock.fixed(Instant.ofEpochMilli(fixedMillis), ZoneOffset.UTC)

    // 每個 test 在 runTest 內才建立
    private fun newViewModel() = RoomViewModel(
        "a1",
        GetRoomUseCase(roomRepo),
        ObserveRoomMessagesUseCase(messageRepo, userRepo),
        SendMessageUseCase(messageRepo),
        ObserveCurrentUserUseCase(userRepo),
        clock,
    )

    // 房間請求成功、messages flow emit 一份 list，並跑完
    private fun TestScope.completeLoad(messages: List<Message> = ascending) {
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesResult.Success(messages))
        advanceUntilIdle()
    }

    // uiState 可能用 stateIn（WhileSubscribed / Lazily）實作，沒有 collector 時不會更新；
    // 所以每個 ViewModel 測試建立 ViewModel 後都先在 backgroundScope 開一個 collector
    private fun TestScope.collectUiState(viewModel: RoomViewModel): Job {
        return backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
    }

    private fun RoomViewModel.loaded() = uiState.value.content as RoomContent.Loaded

    // ---- RoomUiState.sendEnabled（直接測） ----

    private fun loadedState(
        input: String,
        isSending: Boolean = false,
        availability: SendAvailability = SendAvailability.Allowed,
        content: RoomContent = RoomContent.Loaded(detail, emptyList()),
    ) = RoomUiState(
        content = content,
        input = input,
        isSending = isSending,
        availability = availability,
    )

    @Test
    fun sendEnabled_blank_isFalse() {
        assertFalse(loadedState("").sendEnabled)
    }

    @Test
    fun sendEnabled_whitespaceOnly_isFalse() {
        assertFalse(loadedState("   ").sendEnabled)
    }

    // 😀 是 surrogate pair（length 2），100 個仍是 100 code points
    @Test
    fun sendEnabled_100CodePoints_isTrue() {
        assertTrue(loadedState("😀".repeat(100)).sendEnabled)
    }

    @Test
    fun sendEnabled_101CodePoints_isFalse() {
        assertFalse(loadedState("😀".repeat(101)).sendEnabled)
    }

    @Test
    fun sendEnabled_isSending_isFalse() {
        assertFalse(loadedState("hi", isSending = true).sendEnabled)
    }

    @Test
    fun sendEnabled_loginRequired_isFalse() {
        assertFalse(loadedState("hi", availability = SendAvailability.LoginRequired).sendEnabled)
    }

    // 內容還沒載入（其他條件都合法）：不能送出
    @Test
    fun sendEnabled_contentNotLoaded_isFalse() {
        assertFalse(loadedState("hi", content = RoomContent.Loading).sendEnabled)
    }

    // ---- 載入 ----

    @Test
    fun load_success_showsMessagesFromRepository() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        val state = viewModel.loaded()
        assertEquals(detail, state.detail)
        assertEquals(listOf(1L, 2L, 3L), state.messages.map { it.id })
    }

    // 兩個請求要同時發出：在任何一個完成之前，room 與 messages 都已經開始
    @Test
    fun load_startsRoomAndMessagesInParallel() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()

        assertEquals(RoomContent.Loading, viewModel.uiState.value.content)
        assertEquals(listOf("a1"), roomRepo.roomCalls)
        assertEquals(listOf("a1"), messageRepo.roomMessagesCalls)
    }

    @Test
    fun load_roomNotFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.NotFound)
        messageRepo.emitMessages(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomContent.NotFound, viewModel.uiState.value.content)
    }

    @Test
    fun load_messagesNotFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesResult.NotFound)
        advanceUntilIdle()

        assertEquals(RoomContent.NotFound, viewModel.uiState.value.content)
    }

    @Test
    fun load_roomFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
    }

    @Test
    fun load_messagesFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()

        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
    }

    @Test
    fun retry_fromError_showsLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()
        assertEquals(RoomContent.Error, viewModel.uiState.value.content)

        viewModel.retry()
        runCurrent()
        assertEquals(RoomContent.Loading, viewModel.uiState.value.content)

        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesResult.Success(ascending))
        advanceUntilIdle()

        assertEquals(listOf(1L, 2L, 3L), viewModel.loaded().messages.map { it.id })
    }

    @Test
    fun retry_whileLoading_doesNotCallAgain() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()

        viewModel.retry()
        runCurrent()

        assertEquals(1, roomRepo.roomCalls.size)
        assertEquals(1, messageRepo.roomMessagesCalls.size)
    }

    // B2a 的目標：回到 Loading 不會丟掉草稿
    @Test
    fun input_survivesRetry() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()
        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
        viewModel.onInputChange("draft")
        runCurrent()

        viewModel.retry()
        runCurrent()

        assertEquals(RoomContent.Loading, viewModel.uiState.value.content)
        assertEquals("draft", viewModel.uiState.value.input)
    }

    // 進背景（collector 停止超過 5 秒）再回來：整個 uiState（channelFlow + stateIn(Lazily)）都是 Lazily，不重抓、不閃 Loading
    @Test
    fun background_returnDoesNotReload() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        val collector = collectUiState(viewModel)
        completeLoad()
        assertTrue(viewModel.uiState.value.content is RoomContent.Loaded)

        collector.cancel()
        advanceTimeBy(10_000)
        collectUiState(viewModel)
        runCurrent()

        assertTrue(viewModel.uiState.value.content is RoomContent.Loaded)
        assertEquals(1, roomRepo.roomCalls.size)
    }

    // ---- availability ----

    @Test
    fun availability_loadedUser_isAllowed() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Loaded(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.Allowed, viewModel.uiState.value.availability)
    }

    @Test
    fun availability_guest_isLoginRequired() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.LoginRequired, viewModel.uiState.value.availability)
    }

    // 登入後 Guest → Loaded：availability 跟著變，訊息和輸入不能掉
    @Test
    fun availability_guestToLoaded_keepsMessagesAndInput() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        viewModel.onInputChange("draft")

        userRepo.current.value = CurrentUser.Loaded(user)
        advanceUntilIdle()

        assertEquals(SendAvailability.Allowed, viewModel.uiState.value.availability)
        assertEquals("draft", viewModel.uiState.value.input)
        assertEquals(listOf(1L, 2L, 3L), viewModel.loaded().messages.map { it.id })
    }

    // ---- send ----

    private fun TestScope.loadedAsUser(): RoomViewModel {
        userRepo.current.value = CurrentUser.Loaded(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        return viewModel
    }

    @Test
    fun send_success_clearsInputAndListComesFromRepository() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("  hi  ")

        viewModel.send()
        runCurrent()
        assertTrue(viewModel.uiState.value.isSending)
        assertEquals(listOf("a1" to "  hi  "), messageRepo.sendCalls)

        messageRepo.completeSend(SendMessageResult.Success(msg(4, "  hi  ")))
        advanceUntilIdle()

        assertEquals("", viewModel.uiState.value.input)
        assertFalse(viewModel.uiState.value.isSending)
        // ViewModel 自己不合併：repository emit 之前 list 不變
        assertEquals(listOf(1L, 2L, 3L), viewModel.loaded().messages.map { it.id })

        // list 由 repository 自己 emit 新的，不是 ViewModel 合併
        messageRepo.emitMessages(RoomMessagesResult.Success(listOf(msg(1), msg(2), msg(3), msg(4, "  hi  "))))
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L, 4L), viewModel.loaded().messages.map { it.id })
    }

    @Test
    fun send_invalidContent_keepsInputAndSetsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()

        val error = SendMessageResult.InvalidContent("content_invalid")
        messageRepo.completeSend(error)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(error, state.sendError)
        assertEquals("hi", state.input)
        assertFalse(state.isSending)
    }

    @Test
    fun send_rateLimited_keepsInputAndSetsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()

        val error = SendMessageResult.RateLimited(5)
        messageRepo.completeSend(error)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(error, state.sendError)
        assertEquals("hi", state.input)
    }

    // 送出失敗後 sendError 還在、輸入沒改：可以直接再送（sendEnabled 不看 sendError）
    @Test
    fun send_afterError_canSendAgainWithoutEditing() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()
        messageRepo.completeSend(SendMessageResult.RateLimited(30))
        advanceUntilIdle()
        assertEquals(SendMessageResult.RateLimited(30), viewModel.uiState.value.sendError)

        viewModel.send()
        runCurrent()

        // 再送一次時，上一次的錯誤要先清掉
        assertEquals(null, viewModel.uiState.value.sendError)
        assertEquals(listOf("a1" to "hi", "a1" to "hi"), messageRepo.sendCalls)
    }

    // RoomNotFound 只顯示錯誤，不把整頁切成 NotFound
    @Test
    fun send_roomNotFound_onlySetsSendError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()

        messageRepo.completeSend(SendMessageResult.RoomNotFound)
        advanceUntilIdle()

        assertEquals(SendMessageResult.RoomNotFound, viewModel.uiState.value.sendError)
    }

    @Test
    fun send_failure_keepsInputAndSetsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()

        val error = SendMessageResult.Failure(ApiError.NetworkError)
        messageRepo.completeSend(error)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(error, state.sendError)
        assertEquals("hi", state.input)
    }

    @Test
    fun send_twiceWhileInFlight_callsUseCaseOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()
        viewModel.send()
        runCurrent()

        assertEquals(1, messageRepo.sendCalls.size)
    }

    @Test
    fun send_loginRequired_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        viewModel.onInputChange("hi")

        viewModel.send()
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 內容還在載入：send() 不能打 use case（和送出按鈕同一套 sendEnabled）
    @Test
    fun send_whileLoading_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Loaded(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        viewModel.onInputChange("hi")

        viewModel.send()
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 已登入但內容只有空白：send() 不能打 use case
    @Test
    fun send_blankInput_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("   ")

        viewModel.send()
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 😀 是 surrogate pair（length 2），101 個 code points 超過上限：send() 不能打 use case
    @Test
    fun send_over100CodePoints_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("😀".repeat(101))

        viewModel.send()
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    @Test
    fun onInputChange_clearsSendError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("hi")
        viewModel.send()
        runCurrent()
        messageRepo.completeSend(SendMessageResult.RoomNotFound)
        advanceUntilIdle()
        assertEquals(SendMessageResult.RoomNotFound, viewModel.uiState.value.sendError)

        viewModel.onInputChange("hi!")
        // uiState 可能是 combine + stateIn 出來的，要讓 dispatcher 跑過才會反映剛寫入的值
        runCurrent()

        assertEquals(null, viewModel.uiState.value.sendError)
        assertEquals("hi!", viewModel.uiState.value.input)
    }

    // ---- launchQueue（要飛的即時訊息）----

    private fun TestScope.loadedViewModel(): RoomViewModel {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        return viewModel
    }

    private fun emitLive(vararg live: Message) {
        messageRepo.emitMessages(
            RoomMessagesResult.Success(ascending + live, effects = live.map { DanmakuEffect.Launch(it) }),
        )
    }

    private fun emitEffects(vararg effects: DanmakuEffect) {
        messageRepo.emitMessages(RoomMessagesResult.Success(ascending, effects = effects.toList()))
    }

    @Test
    fun launchQueue_emissionWithLaunch_isInQueue() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        emitLive(msg(4))
        advanceUntilIdle()

        assertEquals(listOf(4L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    // 兩次 emission 接連到、collector 中間沒讀：兩則都要在佇列裡，依順序
    @Test
    fun launchQueue_twoBackToBackEmissions_bothInQueueInOrder() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        emitLive(msg(4))
        emitLive(msg(5))
        advanceUntilIdle()

        assertEquals(listOf(4L, 5L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun launchQueue_emissionWithoutEffects_queueUnchanged() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(msg(4))
        advanceUntilIdle()

        messageRepo.emitMessages(RoomMessagesResult.Success(ascending + msg(4)))
        advanceUntilIdle()

        assertEquals(listOf(4L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun onLaunched_removesOnlyThatId() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(msg(4))
        emitLive(msg(5))
        advanceUntilIdle()

        viewModel.onLaunched(4)
        advanceUntilIdle()

        assertEquals(listOf(5L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun onLaunched_unknownId_noChange() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(msg(4))
        advanceUntilIdle()

        viewModel.onLaunched(99)
        advanceUntilIdle()

        assertEquals(listOf(4L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun removeUser_addsToDanmakuHiddenUserIds() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        emitEffects(DanmakuEffect.RemoveUser(7))
        advanceUntilIdle()

        assertTrue(7L in viewModel.uiState.value.danmakuHiddenUserIds)
    }

    // 還在佇列等的、被隱藏者的訊息要拿掉，別人的留著
    @Test
    fun removeUser_removesThatUsersQueuedMessages_keepsOthers() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(Message(4, 7, "u7", "m4"), Message(5, 8, "u8", "m5"))
        advanceUntilIdle()

        emitEffects(DanmakuEffect.RemoveUser(7))
        advanceUntilIdle()

        assertEquals(listOf(5L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    // Launch 進佇列時蓋的是注入的 Clock 的 millis
    @Test
    fun launchQueue_launchIsStampedWithClockMillis() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        emitLive(msg(4))
        advanceUntilIdle()

        assertEquals(listOf(fixedMillis), viewModel.uiState.value.launchQueue.map { it.enqueuedAtMillis })
    }

    // nowMillis() 回的是注入的 Clock 的 millis
    @Test
    fun nowMillis_returnsInjectedClockMillis() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        assertEquals(fixedMillis, viewModel.nowMillis())
    }
}
