package io.github.jay41chen.danmaku.ui.wake

import io.github.jay41chen.danmaku.FakeServerRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.repository.AppForegroundRepository
import io.github.jay41chen.danmaku.domain.usecase.ObserveAppForegroundUseCase
import io.github.jay41chen.danmaku.domain.usecase.WakeServerUseCase
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeGateViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeServerRepository()

    // 前景訊號：起始 true（和真的 ProcessLifecycle 訂閱時立刻給目前值一致）
    private class FakeForeground : AppForegroundRepository {
        val state = MutableStateFlow(true)
        override val isForeground: Flow<Boolean> = state
    }

    // 可手動前進的 wall-clock
    private class FakeClock(var nowMillis: Long = 1_000_000L) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(nowMillis)
    }

    private val foreground = FakeForeground()
    private val clock = FakeClock()
    private val tenMinutes = 10 * 60 * 1000L

    // viewModelScope 在建構時就綁定 Main dispatcher，要等 rule 設好 Main 之後（by lazy）才建立
    private val viewModel by lazy { WakeGateViewModel(WakeServerUseCase(repo), ObserveAppForegroundUseCase(foreground), clock) }

    // 記錄 state 出現過的每個值（StateFlow 會合併，所以要邊跑邊收）
    private fun TestScope.recordStates(): MutableList<WakeGateState> {
        val seen = mutableListOf<WakeGateState>()
        viewModel.state.onEach { seen += it.gate }.launchIn(backgroundScope)
        runCurrent()
        return seen
    }

    // 只驗最後的值是 (Ready, true)；「同一次 update 一起改」靠 WakeGateViewModel 的結構保證，這個 test 抓不到拆成兩次 update 的退化
    // （StandardTestDispatcher 下 StateFlow 會合併沒有 suspend 隔開的中間值）
    @Test
    fun state_firstCheckSucceeds_endsReadyWithGateOpened() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = true
        repo.pingDelayMillis = 500
        val all = mutableListOf<WakeGateUiState>()
        viewModel.state.onEach { all += it }.launchIn(backgroundScope)
        runCurrent()

        advanceTimeBy(500)
        runCurrent()

        assertEquals(WakeGateUiState(WakeGateState.Ready, true), viewModel.state.value)
        assertFalse(all.contains(WakeGateUiState(WakeGateState.Ready, false)))
    }

    @Test
    fun state_initially_isCheckingWithoutText() = runTest(mainDispatcherRule.testDispatcher) {
        repo.pingDelayMillis = 10_000
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)
    }

    // state 是 Lazily：沒人收集就不能開始首次檢查（不在 init 放非同步工作）
    @Test
    fun state_beforeCollected_noWakeServerCall() = runTest(mainDispatcherRule.testDispatcher) {
        repo.pingDelayMillis = 10_000
        viewModel
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(0, repo.pingCalls)

        recordStates()
        assertEquals(1, repo.pingCalls)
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

            assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
            assertFalse(seen.contains(WakeGateState.Checking(true)))
            // 安靜期計時器也要被取消：過了 1 秒狀態仍是 Ready
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
        }

    // server 慢：999 ms 還是安靜，1000 ms 才顯示文字，之後 ping 成功 → Ready
    @Test
    fun state_slowServer_showsTextAtOneSecondThenReady() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = true
        repo.pingDelayMillis = 5_000
        recordStates()

        advanceTimeBy(999)
        runCurrent()
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value.gate)

        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
    }

    @Test(timeout = 10_000)
    fun state_alwaysFails_failedAtDeadline() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()

        advanceTimeBy(89_999)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value.gate)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value.gate)
    }

    // Failed 後重試：立刻 Checking(true)（不再靜默）；之後 server 醒了 → Ready
    @Test(timeout = 10_000)
    fun retry_fromFailed_showsTextImmediatelyThenReady() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value.gate)

        repo.ok = true
        repo.pingDelayMillis = 100
        viewModel.onIntent(WakeGateIntent.RetryClicked)
        // state 經 stateIn 多一次分派才更新，所以要 runCurrent；ping 設 100 ms 延遲，才看得到 Checking(true)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value.gate)

        advanceTimeBy(100)
        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
    }

    // 收集者離開再回來（例如旋轉）：state 是 Lazily、不會因為沒人收集而停止，所以不會再跑一次首次檢查
    @Test(timeout = 10_000)
    fun state_collectorRestarts_doesNotCheckAgain() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = true
        repo.pingDelayMillis = 10_000
        val first = viewModel.state.onEach { }.launchIn(this)
        runCurrent()
        assertEquals(1, repo.pingCalls)

        first.cancel()
        runCurrent()

        viewModel.state.onEach { }.launchIn(backgroundScope)
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(1, repo.pingCalls)
    }

    // Checking 時按重試（理論上沒有按鈕，但 API 要擋住）：不能多開一輪 loop
    @Test(timeout = 10_000)
    fun retry_whileChecking_isIgnored() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()
        assertEquals(1, repo.pingCalls)

        viewModel.onIntent(WakeGateIntent.RetryClicked)
        runCurrent()

        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)
        assertEquals(1, repo.pingCalls)
        // 之後仍只有一個 loop：2 秒後只多 1 次 ping
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2, repo.pingCalls)
    }

    // 背景 → 前景；中間讓 wall-clock 走 backgroundMillis
    private fun TestScope.backgroundThenReturn(backgroundMillis: Long) {
        foreground.state.value = false
        runCurrent()
        clock.nowMillis += backgroundMillis
        foreground.state.value = true
        runCurrent()
    }

    private fun TestScope.readyFirst() {
        repo.ok = true
        recordStates()
        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
        assertEquals(1, repo.pingCalls)
    }

    // 起始的 true 沒有背景時間，不能觸發重檢
    @Test
    fun foreground_initialTrue_doesNotRecheck() = runTest(mainDispatcherRule.testDispatcher) {
        readyFirst()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, repo.pingCalls)
    }

    @Test
    fun foreground_backgroundUnderTenMinutes_noRecheck() = runTest(mainDispatcherRule.testDispatcher) {
        readyFirst()
        backgroundThenReturn(tenMinutes - 1)
        assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
        assertEquals(1, repo.pingCalls)
    }

    // 剛好 10 分鐘就重檢：靜默期內不顯示文字，server 醒著 → 回 Ready 且文字沒出現過
    @Test
    fun foreground_backgroundTenMinutes_rechecksOnceWithQuietPeriod() = runTest(mainDispatcherRule.testDispatcher) {
        readyFirst()
        repo.pingDelayMillis = 500
        val seen = recordStates()
        seen.clear()

        backgroundThenReturn(tenMinutes)
        assertEquals(2, repo.pingCalls)
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)

        advanceTimeBy(500)
        runCurrent()
        assertEquals(WakeGateState.Ready, viewModel.state.value.gate)
        assertFalse(seen.contains(WakeGateState.Checking(true)))
        assertEquals(2, repo.pingCalls)
    }

    // server 睡了：1 秒後才顯示文字（安靜期照用）
    @Test
    fun foreground_recheckSlowServer_textAppearsAfterOneSecond() = runTest(mainDispatcherRule.testDispatcher) {
        readyFirst()
        repo.pingDelayMillis = 5_000
        backgroundThenReturn(tenMinutes)

        advanceTimeBy(999)
        runCurrent()
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(WakeGateState.Checking(true), viewModel.state.value.gate)
    }

    @Test(timeout = 10_000)
    fun foreground_returnWhileFailed_noExtraCheck() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value.gate)
        val calls = repo.pingCalls

        backgroundThenReturn(tenMinutes * 2)
        assertEquals(WakeGateState.Failed, viewModel.state.value.gate)
        assertEquals(calls, repo.pingCalls)
    }

    @Test(timeout = 10_000)
    fun foreground_returnWhileChecking_noExtraCheck() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()
        assertEquals(1, repo.pingCalls)

        backgroundThenReturn(tenMinutes * 2)
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)
        assertEquals(1, repo.pingCalls)
    }

    // 回前景一次只重檢一次：之後沒有再進背景，不會再觸發
    @Test
    fun foreground_afterRecheck_notRepeated() = runTest(mainDispatcherRule.testDispatcher) {
        readyFirst()
        backgroundThenReturn(tenMinutes)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, repo.pingCalls)
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, repo.pingCalls)
    }

    // gateOpenedOnce：Ready 前是 false；Ready 後即使重檢回 Checking 也保持 true
    @Test
    fun gateOpenedOnce_falseUntilFirstReady_thenStaysTrueDuringRecheck() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = true
        repo.pingDelayMillis = 500
        recordStates()
        assertFalse(viewModel.state.value.gateOpenedOnce)

        advanceTimeBy(500)
        runCurrent()
        assertTrue(viewModel.state.value.gateOpenedOnce)

        repo.pingDelayMillis = 5_000
        backgroundThenReturn(tenMinutes)
        assertEquals(WakeGateState.Checking(false), viewModel.state.value.gate)
        assertTrue(viewModel.state.value.gateOpenedOnce)
    }

    // 首次檢查失敗：gateOpenedOnce 仍是 false（閘門要取代內容）
    @Test(timeout = 10_000)
    fun gateOpenedOnce_firstCheckFailed_stillFalse() = runTest(mainDispatcherRule.testDispatcher) {
        repo.ok = false
        recordStates()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(WakeGateState.Failed, viewModel.state.value.gate)
        assertFalse(viewModel.state.value.gateOpenedOnce)
    }
}
