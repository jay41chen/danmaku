package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.usecase.DismissExpiredLoginUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveExpiredLoginUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveLoggedInUseCase
import io.github.jay41chen.danmaku.ui.session.SessionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeAuthRepository()
    // viewModelScope 在建構時就綁定 Main dispatcher，要等 rule 設好 Main 之後（by lazy，第一次用到時）才建立
    private val viewModel by lazy {
        MainViewModel(
            ObserveLoggedInUseCase(repo),
            ObserveExpiredLoginUseCase(repo),
            DismissExpiredLoginUseCase(repo),
        )
    }

    // Lazily 要有 collector 才會開始上游；collector 在 backgroundScope，advanceUntilIdle 不會跑 background 工作，所以用 runCurrent
    private fun kotlinx.coroutines.test.TestScope.subscribe() {
        viewModel.session.launchIn(backgroundScope)
        runCurrent()
    }

    // 上游還沒發值之前，初始值是 Loading（不能一開始就當成登出而閃出 Login 畫面）
    @Test
    fun session_beforeUpstreamEmits_isLoading() = runTest(mainDispatcherRule.testDispatcher) {
        assertEquals(SessionState.Loading, viewModel.session.value)
    }

    // 有 token → LoggedIn
    @Test
    fun session_whenLoggedIn_isLoggedIn() = runTest(mainDispatcherRule.testDispatcher) {
        repo.loggedIn.value = true
        subscribe()

        assertEquals(SessionState.LoggedIn, viewModel.session.value)
    }

    // 沒 token → LoggedOut
    @Test
    fun session_whenLoggedOut_isLoggedOut() = runTest(mainDispatcherRule.testDispatcher) {
        repo.loggedIn.value = false
        subscribe()

        assertEquals(SessionState.LoggedOut, viewModel.session.value)
    }

    // token 被清掉（登出 / refresh 失敗）後，LoggedIn 要切到 LoggedOut；再登入又切回來
    @Test
    fun session_followsUpstreamChanges() = runTest(mainDispatcherRule.testDispatcher) {
        repo.loggedIn.value = true
        subscribe()
        assertEquals(SessionState.LoggedIn, viewModel.session.value)

        repo.loggedIn.value = false
        runCurrent()
        assertEquals(SessionState.LoggedOut, viewModel.session.value)

        repo.loggedIn.value = true
        runCurrent()
        assertEquals(SessionState.LoggedIn, viewModel.session.value)
    }

    // 沒有過期提示時是 null
    @Test
    fun expiredLogin_initially_isNull() = runTest(mainDispatcherRule.testDispatcher) {
        assertNull(viewModel.expiredLogin.value)
    }

    // repo 的過期提示原樣傳出來，清掉之後也跟著變 null
    @Test
    fun expiredLogin_passesThroughRepository() = runTest(mainDispatcherRule.testDispatcher) {
        repo.expired.value = ExpiredLogin(1, "A")
        assertEquals(ExpiredLogin(1, "A"), viewModel.expiredLogin.value)

        repo.expired.value = null
        assertNull(viewModel.expiredLogin.value)
    }

    // UI 顯示完提示：用同一個 userId 呼叫 dismiss
    @Test
    fun onExpiredLoginShown_callsDismissWithThatId() = runTest(mainDispatcherRule.testDispatcher) {
        viewModel.onExpiredLoginShown(7)

        assertEquals(listOf(7L), repo.dismissCalls)
    }
}
