package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.FakeMessageRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.FakeUserRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.SendError
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.DiscardPendingSendUseCase
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountStateUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePendingSendsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.ResendMessageUseCase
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

    private fun pending(key: String, status: PendingSendStatus, publicId: String = "a1", owner: Long = 7) =
        PendingSend(key, publicId, "c-$key", owner, status)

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
        ResendMessageUseCase(messageRepo),
        DiscardPendingSendUseCase(messageRepo),
        ObservePendingSendsUseCase(messageRepo),
        ObserveAccountStateUseCase(userRepo),
        clock,
    )

    // 房間請求成功、messages flow emit 一份 list，並跑完
    private fun TestScope.completeLoad(messages: List<Message> = ascending) {
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesState.Loaded(messages))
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
        pendingSends: List<PendingSend> = emptyList(),
        availability: SendAvailability = SendAvailability.Allowed,
        content: RoomContent = RoomContent.Loaded(detail, emptyList()),
    ) = RoomUiState(
        content = content,
        input = input,
        pendingSends = pendingSends,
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
    fun sendEnabled_pendingSending_isFalse() {
        assertFalse(loadedState("hi", pendingSends = listOf(pending("k1", PendingSendStatus.Sending))).sendEnabled)
    }

    // Failed 的待送紀錄不擋送出
    @Test
    fun sendEnabled_pendingFailed_isTrue() {
        val failed = pending("k1", PendingSendStatus.Failed(SendError.RoomNotFound))
        assertTrue(loadedState("hi", pendingSends = listOf(failed)).sendEnabled)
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
        messageRepo.emitMessages(RoomMessagesState.Loaded(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomContent.NotFound, viewModel.uiState.value.content)
    }

    @Test
    fun load_messagesNotFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesState.NotFound)
        advanceUntilIdle()

        assertEquals(RoomContent.NotFound, viewModel.uiState.value.content)
    }

    @Test
    fun load_roomFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Other(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesState.Loaded(emptyList()))
        advanceUntilIdle()

        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
    }

    @Test
    fun load_messagesFailure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesState.Failed(ApiError.NetworkError))
        advanceUntilIdle()

        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
    }

    @Test
    fun reload_fromError_showsLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Other(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesState.Loaded(emptyList()))
        advanceUntilIdle()
        assertEquals(RoomContent.Error, viewModel.uiState.value.content)

        viewModel.onIntent(RoomIntent.ReloadClicked)
        runCurrent()
        assertEquals(RoomContent.Loading, viewModel.uiState.value.content)

        roomRepo.completeRoom(RoomResult.Success(detail))
        messageRepo.emitMessages(RoomMessagesState.Loaded(ascending))
        advanceUntilIdle()

        assertEquals(listOf(1L, 2L, 3L), viewModel.loaded().messages.map { it.id })
    }

    @Test
    fun reload_whileLoading_doesNotCallAgain() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()

        viewModel.onIntent(RoomIntent.ReloadClicked)
        runCurrent()

        assertEquals(1, roomRepo.roomCalls.size)
        assertEquals(1, messageRepo.roomMessagesCalls.size)
    }

    // B2a 的目標：回到 Loading 不會丟掉草稿
    @Test
    fun input_survivesReload() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        roomRepo.completeRoom(RoomResult.Other(ApiError.NetworkError))
        messageRepo.emitMessages(RoomMessagesState.Loaded(emptyList()))
        advanceUntilIdle()
        assertEquals(RoomContent.Error, viewModel.uiState.value.content)
        viewModel.onIntent(RoomIntent.InputChanged("draft"))
        runCurrent()

        viewModel.onIntent(RoomIntent.ReloadClicked)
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
        userRepo.current.value = AccountState.LoggedIn(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.Allowed, viewModel.uiState.value.availability)
    }

    @Test
    fun availability_guest_isLoginRequired() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()

        assertEquals(SendAvailability.LoginRequired, viewModel.uiState.value.availability)
    }

    // 登入後 Guest → Loaded：availability 跟著變，訊息和輸入不能掉
    @Test
    fun availability_guestToLoaded_keepsMessagesAndInput() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        viewModel.onIntent(RoomIntent.InputChanged("draft"))

        userRepo.current.value = AccountState.LoggedIn(user)
        advanceUntilIdle()

        assertEquals(SendAvailability.Allowed, viewModel.uiState.value.availability)
        assertEquals("draft", viewModel.uiState.value.input)
        assertEquals(listOf(1L, 2L, 3L), viewModel.loaded().messages.map { it.id })
    }

    // ---- send ----

    private fun TestScope.loadedAsUser(): RoomViewModel {
        userRepo.current.value = AccountState.LoggedIn(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        return viewModel
    }

    // 新行為：按送出當下輸入框就清掉，use case 收到原樣的內容；結果不再經 ViewModel 回報
    @Test
    fun send_clearsInputImmediatelyAndCallsUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onIntent(RoomIntent.InputChanged("  hi  "))

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals("", viewModel.uiState.value.input)
        assertEquals(listOf("a1" to "  hi  "), messageRepo.sendCalls)
        // ownerUserId = 按送出當下的 selfId
        assertEquals(listOf(7L), messageRepo.sendOwners)
    }

    // 換帳號：A 的待送列在 B 登入後從畫面消失（repository 依 userId 過濾，ViewModel 要跟著新的 userId 重新訂閱）
    @Test
    fun pendingSends_switchUser_hidesPreviousUsersRows() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser() // user 7
        val rowOfA = pending("kA", PendingSendStatus.Failed(SendError.RoomNotFound), owner = 7)
        val rowOfB = pending("kB", PendingSendStatus.Failed(SendError.RoomNotFound), owner = 8)
        messageRepo.setPending(listOf(rowOfA, rowOfB))
        advanceUntilIdle()
        assertEquals(listOf("kA"), viewModel.uiState.value.pendingSends.map { it.key })

        userRepo.current.value = AccountState.LoggedIn(User(8, "bob"))
        advanceUntilIdle()

        assertEquals(listOf("kB"), viewModel.uiState.value.pendingSends.map { it.key })
        assertEquals(listOf<Long?>(7L, 8L), messageRepo.pendingSendsUserIds)
        // 舊帳號（7）的訂閱要被取消，只剩新帳號（8）
        assertEquals(listOf<Long?>(8L), messageRepo.activePendingSendsUserIds)

        // 換人後只有舊帳號的資料變動：畫面仍只能是 B 的列
        messageRepo.setPending(listOf(rowOfA, rowOfB, pending("kA2", PendingSendStatus.Sending, owner = 7)))
        advanceUntilIdle()
        assertEquals(listOf("kB"), viewModel.uiState.value.pendingSends.map { it.key })
    }

    // 同一個人的 AccountState 再 emit（id 相同、暱稱不同）：不重新訂閱
    @Test
    fun pendingSends_sameUserEmittedAgain_doesNotResubscribe() = runTest(mainDispatcherRule.testDispatcher) {
        loadedAsUser() // user 7
        advanceUntilIdle()

        userRepo.current.value = AccountState.LoggedIn(User(7, "renamed"))
        advanceUntilIdle()

        assertEquals(listOf<Long?>(7L), messageRepo.pendingSendsUserIds)
    }

    // 登出變訪客：待送列清空
    @Test
    fun pendingSends_switchToGuest_isEmpty() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        messageRepo.setPending(listOf(pending("kA", PendingSendStatus.Failed(SendError.RoomNotFound))))
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.pendingSends.size)

        userRepo.current.value = AccountState.Guest
        advanceUntilIdle()

        assertEquals(emptyList<PendingSend>(), viewModel.uiState.value.pendingSends)
    }

    @Test
    fun pendingSends_fromRepository_appearInState() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        val list = listOf(pending("k1", PendingSendStatus.Sending))

        messageRepo.setPending(list)
        advanceUntilIdle()

        assertEquals(listOf("a1"), messageRepo.pendingSendsCalls)
        assertEquals(list, viewModel.uiState.value.pendingSends)
    }

    // 有 Sending 的待送紀錄時送出鈕關掉；變成 Failed 後可以再送
    @Test
    fun send_whilePendingSending_blocked_thenAllowedAfterFailed() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onIntent(RoomIntent.InputChanged("hi"))
        viewModel.onIntent(RoomIntent.SendClicked)
        messageRepo.setPending(listOf(pending("k1", PendingSendStatus.Sending)))
        advanceUntilIdle()
        viewModel.onIntent(RoomIntent.InputChanged("next"))
        runCurrent()
        assertFalse(viewModel.uiState.value.sendEnabled)

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()
        assertEquals(1, messageRepo.sendCalls.size)

        messageRepo.setPending(listOf(pending("k1", PendingSendStatus.Failed(SendError.RoomNotFound))))
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sendEnabled)
    }

    @Test
    fun resend_callsResendUseCaseWithKey() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()

        viewModel.onIntent(RoomIntent.ResendClicked("k1"))
        runCurrent()

        assertEquals(listOf("k1"), messageRepo.resendCalls)
    }

    @Test
    fun discard_callsDiscardUseCaseWithKey() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()

        viewModel.onIntent(RoomIntent.DiscardClicked("k1"))
        runCurrent()

        assertEquals(listOf("k1"), messageRepo.discardCalls)
    }

    // WebSocket 先把這則送到（list 裡有同 key 的訊息）：待送列不顯示
    @Test
    fun visiblePendingSends_hiddenWhenMessageWithSameKeyLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        messageRepo.setPending(listOf(pending("k1", PendingSendStatus.Sending)))
        advanceUntilIdle()
        assertEquals(listOf("k1"), viewModel.uiState.value.visiblePendingSends.map { it.key })

        messageRepo.emitMessages(RoomMessagesState.Loaded(ascending + msg(4).copy(idempotencyKey = "k1")))
        advanceUntilIdle()

        assertEquals(emptyList<PendingSend>(), viewModel.uiState.value.visiblePendingSends)
    }

    @Test
    fun send_twiceWhileInFlight_callsUseCaseOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onIntent(RoomIntent.InputChanged("hi"))
        viewModel.onIntent(RoomIntent.SendClicked)
        // 真的 repository 會馬上 emit Sending 的待送紀錄
        messageRepo.setPending(listOf(pending("k1", PendingSendStatus.Sending)))
        advanceUntilIdle()
        viewModel.onIntent(RoomIntent.InputChanged("hi"))
        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals(1, messageRepo.sendCalls.size)
    }

    @Test
    fun send_loginRequired_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)
        completeLoad()
        viewModel.onIntent(RoomIntent.InputChanged("hi"))

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 內容還在載入：send() 不能打 use case（和送出按鈕同一套 sendEnabled）
    @Test
    fun send_whileLoading_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.LoggedIn(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        runCurrent()
        viewModel.onIntent(RoomIntent.InputChanged("hi"))

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 已登入但內容只有空白：send() 不能打 use case
    @Test
    fun send_blankInput_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onIntent(RoomIntent.InputChanged("   "))

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // 😀 是 surrogate pair（length 2），101 個 code points 超過上限：send() 不能打 use case
    @Test
    fun send_over100CodePoints_doesNotCallUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedAsUser()
        viewModel.onIntent(RoomIntent.InputChanged("😀".repeat(101)))

        viewModel.onIntent(RoomIntent.SendClicked)
        runCurrent()

        assertEquals(0, messageRepo.sendCalls.size)
    }

    // ---- 更舊的訊息 ----

    @Test
    fun loaded_carriesCanLoadOlderAndOlderLoadStatus() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        messageRepo.emitMessages(
            RoomMessagesState.Loaded(ascending, canLoadOlder = false, olderLoadStatus = OlderLoadStatus.Failed),
        )
        advanceUntilIdle()

        assertFalse(viewModel.loaded().canLoadOlder)
        assertEquals(OlderLoadStatus.Failed, viewModel.loaded().olderLoadStatus)

        messageRepo.emitMessages(
            RoomMessagesState.Loaded(ascending, canLoadOlder = true, olderLoadStatus = OlderLoadStatus.Loading),
        )
        advanceUntilIdle()

        assertTrue(viewModel.loaded().canLoadOlder)
        assertEquals(OlderLoadStatus.Loading, viewModel.loaded().olderLoadStatus)
    }

    @Test
    fun loadOlderAndReturnToNewest_reachTheRepositoryInOrder() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()

        viewModel.onIntent(RoomIntent.LoadOlderRequested)
        viewModel.onIntent(RoomIntent.ReturnToNewestRequested)
        runCurrent()

        assertEquals(
            listOf(1 to RoomMessagesCommand.LoadOlder, 1 to RoomMessagesCommand.ReturnToNewest),
            messageRepo.receivedCommands,
        )
    }

    // 帳號改變會重新訂閱 roomMessages：之後的指令只有新的訂閱收到
    @Test
    fun commands_afterAccountChange_goToTheNewSubscriptionOnly() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        userRepo.current.value = AccountState.LoggedIn(user)
        advanceUntilIdle()
        assertEquals(2, messageRepo.roomMessagesCalls.size)

        viewModel.onIntent(RoomIntent.LoadOlderRequested)
        runCurrent()

        assertEquals(listOf(2 to RoomMessagesCommand.LoadOlder), messageRepo.receivedCommands)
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
            RoomMessagesState.Loaded(ascending + live, effects = live.map { DanmakuEffect.Launch(it) }),
        )
    }

    private fun emitEffects(vararg effects: DanmakuEffect) {
        messageRepo.emitMessages(RoomMessagesState.Loaded(ascending, effects = effects.toList()))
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

        messageRepo.emitMessages(RoomMessagesState.Loaded(ascending + msg(4)))
        advanceUntilIdle()

        assertEquals(listOf(4L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun onLaunched_removesOnlyThatId() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(msg(4))
        emitLive(msg(5))
        advanceUntilIdle()

        viewModel.onIntent(RoomIntent.Launched(4))
        advanceUntilIdle()

        assertEquals(listOf(5L), viewModel.uiState.value.launchQueue.map { it.message.id })
    }

    @Test
    fun onLaunched_unknownId_noChange() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = loadedViewModel()
        emitLive(msg(4))
        advanceUntilIdle()

        viewModel.onIntent(RoomIntent.Launched(99))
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
