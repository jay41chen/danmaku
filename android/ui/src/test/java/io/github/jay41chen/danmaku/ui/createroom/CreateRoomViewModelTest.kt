package io.github.jay41chen.danmaku.ui.createroom

import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.usecase.CreateRoomUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

// CreateRoomViewModel 的規格（使用者實作 NameChanged、SubmitClicked，測試照這張表）：
//   NameChanged(name)：Submitting 時忽略（輸入框 disabled）；其他情況更新 name；status 只有 Failed 會改回 Idle（打字就清掉錯誤），Idle / Created 不動
//   SubmitClicked：
//     !buttonEnabled（名稱空白、Submitting、Created）→ 直接 return，不呼叫 use case
//     否則 status = Submitting，呼叫 use case（傳入目前的 name）；Failed 時不用先打字，直接再按就是重試
//       Success → status = Created(room.publicId)
//       Error   → status = Failed(該結果)
@OptIn(ExperimentalCoroutinesApi::class)
class CreateRoomViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeRoomRepository()
    private val created = CreateRoomResult.Success(Room("new1", "聊天室"))

    private fun newViewModel() = CreateRoomViewModel(CreateRoomUseCase(repo))

    // 初始狀態：空名稱、status = Idle、按鈕不能按
    @Test
    fun initialState() = runTest(mainDispatcherRule.testDispatcher) {
        val state = newViewModel().uiState.value

        assertEquals(CreateRoomUiState(), state)
        assertFalse(state.buttonEnabled)
    }

    // 打字 → name 更新
    @Test
    fun nameChanged_updatesName() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()

        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))

        assertEquals("聊天室", viewModel.uiState.value.name)
        assertTrue(viewModel.uiState.value.buttonEnabled)
    }

    // 打字 → status 從 Failed 改回 Idle
    @Test
    fun nameChanged_clearsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("a"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(CreateRoomResult.LimitReached)
        advanceUntilIdle()
        assertEquals(SubmitStatus.Failed(CreateRoomResult.LimitReached), viewModel.uiState.value.status)

        viewModel.onIntent(CreateRoomIntent.NameChanged("ab"))

        assertEquals(SubmitStatus.Idle, viewModel.uiState.value.status)
    }

    // Created 之後打字 → status 維持 Created、按鈕仍不能按
    @Test
    fun nameChanged_afterCreated_keepsCreated() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("a"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(created)
        advanceUntilIdle()
        assertEquals(SubmitStatus.Created("new1"), viewModel.uiState.value.status)

        viewModel.onIntent(CreateRoomIntent.NameChanged("ab"))

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Created("new1"), state.status)
        assertFalse(state.buttonEnabled)
    }

    // 送出中打字 → 忽略（name 與 status 都不變）
    @Test
    fun nameChanged_whileSubmitting_isIgnored() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("a"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        viewModel.onIntent(CreateRoomIntent.NameChanged("ab"))

        val state = viewModel.uiState.value
        assertEquals("a", state.name)
        assertEquals(SubmitStatus.Submitting, state.status)
    }

    // 名稱空白 → 不呼叫
    @Test
    fun submit_blankName_makesNoCall() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()

        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        advanceUntilIdle()

        assertTrue(repo.createRoomCalls.isEmpty())
        assertEquals(SubmitStatus.Idle, viewModel.uiState.value.status)
    }

    // 只有空白字元 → 不呼叫
    @Test
    fun submit_whitespaceName_makesNoCall() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("   "))

        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        advanceUntilIdle()

        assertTrue(repo.createRoomCalls.isEmpty())
    }

    // 成功 → status = Created(publicId)，按鈕不能再按
    @Test
    fun submit_success_setsCreated() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(created)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Created("new1"), state.status)
        assertFalse(state.buttonEnabled)
    }

    // 名稱不合規定 → status = Failed(InvalidName(code))
    @Test
    fun submit_invalidName_setsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(CreateRoomResult.InvalidName("room_name_length"))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Failed(CreateRoomResult.InvalidName("room_name_length")), state.status)
    }

    // 已達上限 → status = Failed(LimitReached)
    @Test
    fun submit_limitReached_setsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(CreateRoomResult.LimitReached)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Failed(CreateRoomResult.LimitReached), state.status)
    }

    // 其他失敗 → status = Failed(Other)
    @Test
    fun submit_failure_setsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(CreateRoomResult.Other(ApiError.NetworkError))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Failed(CreateRoomResult.Other(ApiError.NetworkError)), state.status)
    }

    // 送出中 → status = Submitting、按鈕不能按
    @Test
    fun submit_inFlight_isSubmitting() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        val state = viewModel.uiState.value
        assertEquals(SubmitStatus.Submitting, state.status)
        assertFalse(state.buttonEnabled)
    }

    // 送出中再按一次 → 只打一次
    @Test
    fun submit_whileInFlight_callsOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        assertEquals(1, repo.createRoomCalls.size)
    }

    // Failed 之後不打字直接再按 → 重試（再打一次、status = Submitting）
    @Test
    fun submitClicked_afterFailed_withoutTyping_retries() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("a"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(CreateRoomResult.Other(ApiError.NetworkError))
        advanceUntilIdle()
        assertEquals(SubmitStatus.Failed(CreateRoomResult.Other(ApiError.NetworkError)), viewModel.uiState.value.status)

        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        assertEquals(2, repo.createRoomCalls.size)
        assertEquals(SubmitStatus.Submitting, viewModel.uiState.value.status)
    }

    // 成功之後再按 → 不會再打
    @Test
    fun submit_afterSuccess_makesNoSecondCall() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged("聊天室"))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()
        repo.completeCreateRoom(created)
        advanceUntilIdle()

        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        advanceUntilIdle()

        assertEquals(1, repo.createRoomCalls.size)
    }

    // 傳給 use case 的名稱就是目前輸入的 name（不 trim、不改寫）
    @Test
    fun submit_passesExactNameToUseCase() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        viewModel.onIntent(CreateRoomIntent.NameChanged(" a  b "))
        viewModel.onIntent(CreateRoomIntent.SubmitClicked)
        runCurrent()

        assertEquals(listOf(" a  b "), repo.createRoomCalls)
    }
}
