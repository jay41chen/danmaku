package io.github.jay41chen.danmaku.ui.wake

import io.github.jay41chen.danmaku.FakeServerRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.usecase.WakeServerUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeGateViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeServerRepository()

    // viewModelScope 在建構時就綁定 Main dispatcher，要等 rule 設好 Main 之後（by lazy）才建立
    private val viewModel by lazy { WakeGateViewModel(WakeServerUseCase(repo)) }

    // 記錄 state 出現過的每個值（StateFlow 會合併，所以要邊跑邊收）
    private fun TestScope.recordStates(): List<WakeGateState> {
        val seen = mutableListOf<WakeGateState>()
        viewModel.state.onEach { seen += it }.launchIn(backgroundScope)
        runCurrent()
        return seen
    }

    @Test
    fun state_initially_isCheckingWithoutText() = runTest(mainDispatcherRule.testDispatcher) {
        repo.pingDelayMillis = 10_000
        assertEquals(WakeGateState.Checking(false), viewModel.state.value)
    }

    // server 醒著：500 ms 內回應 → 直接 Ready，文字從頭到尾沒出現過（不閃一下）
    @Test
    fun state_serverAnswersWithinQuietPeriod_readyWithoutEverShowingText() =
        runTest(mainDispatcherRule.testDispatcher) {
            repo.ok = true
            repo.pingDelayMillis = 500
            val seen = recordStates()

            advanceTimeBy(501)
            runCurrent()

            assertEquals(WakeGateState.Ready, viewModel.state.value)
            assertFalse(seen.contains(WakeGateState.Checking(true)))
            // 安靜期計時器也要被取消：過了 1 秒狀態仍是 Ready
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(WakeGateState.Ready, viewModel.state.value)
        }

    // server 慢：999 ms 還是安靜，1000 ms 才顯示文字，之後 ping 成功 → Ready
    @Test
    fun state_slowServer_showsTextAtOneSecondThenReady() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = true
        repo.pingDelayMillis = 5_000
        viewModel
        runCurrent()

        advanceTimeBy(999)
        runCurrent()
        assertEquals(WakeGateState.Checking(false), viewModel.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value)

        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value)
    }

    @Test(timeout = 10_000)
    fun state_alwaysFails_failedAtDeadline() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        viewModel
        runCurrent()

        advanceTimeBy(89_999)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value)
    }

    // Failed 後重試：立刻 Checking(true)（不再靜默）；之後 server 醒了 → Ready
    @Test(timeout = 10_000)
    fun retry_fromFailed_showsTextImmediatelyThenReady() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        viewModel
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value)

        repo.ok = true
        viewModel.retry()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value)

        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value)
    }

    // Checking 時按重試（理論上沒有按鈕，但 API 要擋住）：不能多開一輪 loop
    @Test(timeout = 10_000)
    fun retry_whileChecking_isIgnored() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        viewModel
        runCurrent()
        assertEquals(1, repo.pingCalls)

        viewModel.retry()
        runCurrent()

        assertEquals(WakeGateState.Checking(false), viewModel.state.value)
        assertEquals(1, repo.pingCalls)
        // 之後仍只有一個 loop：2 秒後只多 1 次 ping
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2, repo.pingCalls)
    }
}
