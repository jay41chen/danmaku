package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.FakeMessageRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.FakeUserRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.GetRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RoomViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val roomRepo = FakeRoomRepository()
    private val messageRepo = FakeMessageRepository()
    private val userRepo = FakeUserRepository()
    private val detail = RoomDetail(Room("a1", "聊天室"), "jay", Instant.parse("2026-12-04T01:02:03Z"))
    private val user = User(7, "jay")

    // server 回傳新的在前
    private val newestFirst = listOf(msg(3), msg(2), msg(1))

    private fun msg(id: Long, content: String = "m$id") = Message(id, 7, "jay", content)

    // init 就會 load，所以每個 test 在 runTest 內才建立
    private fun newViewModel() = RoomViewModel(
        "a1",
        GetRoomUseCase(roomRepo),
        GetRoomMessagesUseCase(messageRepo),
        SendMessageUseCase(messageRepo),
        ObserveCurrentUserUseCase(userRepo),
    )

    // 兩個請求都成功完成並跑完
    private fun TestScope.completeLoad(messages: List<Message> = newestFirst) {
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.completeHistory(RoomMessagesResult.Success(messages))
        advanceUntilIdle()
    }

    // uiState 可能用 stateIn（WhileSubscribed / Lazily）實作，沒有 collector 時不會更新；
    // 所以每個 ViewModel 測試建立 ViewModel 後都先在 backgroundScope 開一個 collector
    private fun TestScope.collectUiState(viewModel: RoomViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
    }

    private fun RoomViewModel.loaded() = uiState.value as RoomUiState.Loaded

    // ---- RoomUiState.Loaded.sendEnabled（直接測） ----

    private fun loadedState(
        input: String,
        isSending: Boolean = false,
        availability: SendAvailability = SendAvailability.Allowed,
    ) = RoomUiState.Loaded(
        detail = detail,
        messages = emptyList(),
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

    // ---- 載入 ----

    @Test
    fun load_success_showsLoadedWithMessagesAscending() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        val state = viewModel.loaded()
        assertEquals(detail, state.detail)
        assertEquals(listOf(1L, 2L, 3L), state.messages.map { it.id })
    }

    // 兩個請求要同時發出：在任何一個完成之前，room 與 history 都已經開始
    @Test
    fun load_startsRoomAndMessagesInParallel() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()

        assertEquals(RoomUiState.Loading, viewModel.uiState.value)
        assertEquals(listOf("a1"), roomRepo.roomCalls)
        assertEquals(listOf("a1"), messageRepo.historyCalls)
    }

    @Test
    fun load_roomNotFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.NotFound)
        messageRepo.completeHistory(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomUiState.NotFound, viewModel.uiState.value)
    }

    @Test
    fun load_messagesNotFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.completeHistory(RoomMessagesResult.NotFound)
        advanceUntilIdle()

        assertEquals(RoomUiState.NotFound, viewModel.uiState.value)
    }

    @Test
    fun load_roomFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        messageRepo.completeHistory(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomUiState.Error, viewModel.uiState.value)
    }

    @Test
    fun load_messagesFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.completeHistory(RoomMessagesResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()

        assertEquals(RoomUiState.Error, viewModel.uiState.value)
    }

    @Test
    fun retry_fromError_showsLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        messageRepo.completeHistory(RoomMessagesResult.Success(emptyList()))
        advanceUntilIdle()
        assertEquals(RoomUiState.Error, viewModel.uiState.value)

        viewModel.retry()
        runCurrent()
        assertEquals(RoomUiState.Loading, viewModel.uiState.value)

        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.completeHistory(RoomMessagesResult.Success(newestFirst))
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
        assertEquals(1, messageRepo.historyCalls.size)
    }

    // ---- availability ----

    @Test
    fun availability_loadedUser_isAllowed() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Loaded(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.Allowed, viewModel.loaded().availability)
    }

    @Test
    fun availability_guest_isLoginRequired() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.LoginRequired, viewModel.loaded().availability)
    }

    @Test
    fun availability_loadingAndFailed_areUnavailable() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Loading
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        assertEquals(SendAvailability.Unavailable, viewModel.loaded().availability)

        userRepo.current.value = CurrentUser.Failed(ApiError.NetworkError)
        advanceUntilIdle()
        assertEquals(SendAvailability.Unavailable, viewModel.loaded().availability)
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

        val state = viewModel.loaded()
        assertEquals(SendAvailability.Allowed, state.availability)
        assertEquals("draft", state.input)
        assertEquals(listOf(1L, 2L, 3L), state.messages.map { it.id })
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
    fun send_success_mergesMessageAndClearsInput() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onInputChange("  hi  ")

        viewModel.send()
        runCurrent()
        assertTrue(viewModel.loaded().isSending)
        assertEquals(listOf("a1" to "  hi  "), messageRepo.sendCalls)

        messageRepo.completeSend(SendMessageResult.Success(msg(4, "  hi  ")))
        advanceUntilIdle()

        val state = viewModel.loaded()
        assertEquals(listOf(1L, 2L, 3L, 4L), state.messages.map { it.id })
        assertEquals("", state.input)
        assertFalse(state.isSending)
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

        val state = viewModel.loaded()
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

        val state = viewModel.loaded()
        assertEquals(error, state.sendError)
        assertEquals("hi", state.input)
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

        assertEquals(SendMessageResult.RoomNotFound, viewModel.loaded().sendError)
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

        val state = viewModel.loaded()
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

    // 使用者資料還在載入（Unavailable）：內容合法也不能送出
    @Test
    fun send_userUnavailable_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = CurrentUser.Loading
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        viewModel.onInputChange("hi")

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
        assertEquals(SendMessageResult.RoomNotFound, viewModel.loaded().sendError)

        viewModel.onInputChange("hi!")
        // uiState 可能是 combine + stateIn 出來的，要讓 dispatcher 跑過才會反映剛寫入的值
        runCurrent()

        assertEquals(null, viewModel.loaded().sendError)
        assertEquals("hi!", viewModel.loaded().input)
    }
}
