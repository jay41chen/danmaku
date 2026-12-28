package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.FakeAuthRepository
import io.github.jay41chen.danmaku.FakeAuthRepository.LoginCall
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.LoginUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeAuthRepository()
    private val viewModel = LoginViewModel(LoginUseCase(repo))

    private fun typeCredentials() {
        viewModel.onIntent(LoginIntent.UsernameChanged("jay"))
        viewModel.onIntent(LoginIntent.PasswordChanged("secret"))
    }

    // 初始狀態是預設的空 LoginUiState
    @Test
    fun initialState_isEmpty() {
        assertEquals(LoginUiState(), viewModel.uiState.value)
    }

    // 輸入帳號密碼後 state 對應更新，其他欄位不動
    @Test
    fun usernameAndPasswordChanged_updateState() {
        typeCredentials()
        assertEquals(LoginUiState(username = "jay", password = "secret"), viewModel.uiState.value)
    }

    // 請求進行中 isSubmitting 要是 true，完成後才 false；
    // 防 Q779 bug：finally 寫在 launch 外面，導致 isSubmitting 立刻變 false
    @Test
    fun login_whileRequestInFlight_isSubmittingTrue() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()

        assertEquals(true, viewModel.uiState.value.isSubmitting)
        assertEquals(listOf(LoginCall("jay", "secret", null)), repo.calls)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()

        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 成功：loginSucceeded 變 true；失敗時不會變（見 login_failure_setsError）
    @Test
    fun login_success_leavesNoErrorAndStopsLoading() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()
        repo.complete(LoginResult.Success(User(1, "Jay")))
        advanceUntilIdle()

        assertEquals(
            LoginUiState(
                username = "jay",
                password = "secret",
                isSubmitting = false,
                error = null,
                loginSucceeded = true,
            ),
            viewModel.uiState.value,
        )
    }

    // 失敗：設定 error，isSubmitting 為 false
    @Test
    fun login_failure_setsError() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()
        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()

        assertEquals(
            LoginUiState(
                username = "jay",
                password = "secret",
                isSubmitting = false,
                error = LoginError.LoginFailed(LoginResult.InvalidCredentials),
            ),
            viewModel.uiState.value,
        )
    }

    // 載入中重複點擊只會打一次 repository
    @Test
    fun login_tappedTwiceWhileLoading_callsRepositoryOnce() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()

        assertEquals(1, repo.calls.size)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }

    // 帳號空白時 LoginClicked 不送（IME Done 也會走這裡）
    @Test
    fun login_blankUsername_doesNotCallRepository() = runTest(mainDispatcherRule.testDispatcher) {
        viewModel.onIntent(LoginIntent.PasswordChanged("secret"))
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()

        assertEquals(0, repo.calls.size)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 密碼空白時 LoginClicked 不送
    @Test
    fun login_blankPassword_doesNotCallRepository() = runTest(mainDispatcherRule.testDispatcher) {
        viewModel.onIntent(LoginIntent.UsernameChanged("jay"))
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()

        assertEquals(0, repo.calls.size)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 再次登入時，上一次的 error 要在請求進行中就被清掉
    @Test
    fun login_again_clearsPreviousError() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()
        repo.complete(LoginResult.NetworkError)
        advanceUntilIdle()
        assertEquals(LoginError.LoginFailed(LoginResult.NetworkError), viewModel.uiState.value.error)

        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()

        assertEquals(true, viewModel.uiState.value.isSubmitting)
        assertEquals(null, viewModel.uiState.value.error)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }

    // 密碼和 captcha token 不能出現在 toString()
    @Test
    fun intentToString_doesNotContainSecrets() {
        assertFalse(LoginIntent.PasswordChanged("secret").toString().contains("secret"))
        assertFalse(LoginUiState(password = "secret").toString().contains("secret"))
        assertFalse(LoginIntent.CaptchaTokenReceived("token-1").toString().contains("token-1"))
    }

    // --- captcha ---

    private val firstCall = LoginCall("jay", "secret", null)

    // 用 jay / secret 登入並讓 server 回「要 captcha」；沒進到等待狀態就在這裡失敗，避免後面的斷言空過
    private fun TestScope.loginUntilCaptchaRequired() {
        typeCredentials()
        repo.queuedResults.add(LoginResult.CaptchaRequired("site-key"))
        viewModel.onIntent(LoginIntent.LoginClicked)
        advanceUntilIdle()
        assertNotNull("precondition: CaptchaRequired should set loginAwaitingCaptcha", viewModel.uiState.value.loginAwaitingCaptcha)
    }

    @Test
    fun login_captchaRequired_waitsForCaptchaWithSubmittedCredentials() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onIntent(LoginIntent.LoginClicked)
        runCurrent()
        // 回應到之前改輸入框：記下的要是送出去的那組
        viewModel.onIntent(LoginIntent.UsernameChanged("other"))
        viewModel.onIntent(LoginIntent.PasswordChanged("changed"))
        repo.complete(LoginResult.CaptchaRequired("site-key"))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(LoginAwaitingCaptcha("site-key", "jay", "secret"), state.loginAwaitingCaptcha)
        assertEquals(false, state.isSubmitting)
        assertNull(state.error)
        assertEquals(false, state.buttonEnabled)
    }

    @Test
    fun captchaToken_resendsOriginalCredentialsWithTokenAndSucceeds() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()
        viewModel.onIntent(LoginIntent.UsernameChanged("other"))
        viewModel.onIntent(LoginIntent.PasswordChanged("changed"))

        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
        runCurrent()

        assertEquals(listOf(firstCall, LoginCall("jay", "secret", "token-1")), repo.calls)
        assertEquals(true, viewModel.uiState.value.isSubmitting)
        assertEquals(false, viewModel.uiState.value.buttonEnabled)
        assertNull(viewModel.uiState.value.loginAwaitingCaptcha)

        repo.complete(LoginResult.Success(User(1, "Jay")))
        advanceUntilIdle()

        assertEquals(true, viewModel.uiState.value.loginSucceeded)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    @Test
    fun captchaToken_resendRejectedCredentials_showsLoginFailure() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()
        repo.queuedResults.add(LoginResult.InvalidCredentials)

        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(LoginError.LoginFailed(LoginResult.InvalidCredentials), state.error)
        assertNull(state.loginAwaitingCaptcha)
        assertEquals(false, state.isSubmitting)
    }

    @Test
    fun captchaToken_resendStillRequiresCaptcha_showsRejectedWithoutAnotherCall() =
        runTest(mainDispatcherRule.testDispatcher) {
            loginUntilCaptchaRequired()
            repo.queuedResults.add(LoginResult.CaptchaRequired("site-key"))

            viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals(LoginError.CaptchaRejected, state.error)
            assertNull(state.loginAwaitingCaptcha)
            assertEquals(false, state.isSubmitting)
            assertEquals(2, repo.calls.size)
        }

    @Test
    fun captchaFailed_showsUnavailableAndStopsWaiting() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()

        viewModel.onIntent(LoginIntent.CaptchaFailed)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(LoginError.CaptchaUnavailable, state.error)
        assertNull(state.loginAwaitingCaptcha)
        assertEquals(listOf(firstCall), repo.calls)
    }

    @Test
    fun captchaFailed_afterCancel_showsNoError() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()
        viewModel.onIntent(LoginIntent.CaptchaCancelled)

        viewModel.onIntent(LoginIntent.CaptchaFailed)
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun captchaFailed_whileResendInFlight_isIgnored() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()
        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
        runCurrent()

        viewModel.onIntent(LoginIntent.CaptchaFailed)

        assertNull(viewModel.uiState.value.error)
        assertEquals(true, viewModel.uiState.value.isSubmitting)

        repo.complete(LoginResult.Success(User(1, "Jay")))
        advanceUntilIdle()

        assertEquals(true, viewModel.uiState.value.loginSucceeded)
        assertNull(viewModel.uiState.value.error)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    @Test
    fun captchaCancelled_stopsWaitingWithoutError() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()

        viewModel.onIntent(LoginIntent.CaptchaCancelled)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.loginAwaitingCaptcha)
        assertNull(state.error)
        assertEquals(true, state.buttonEnabled)
    }

    @Test
    fun captchaToken_afterCancel_doesNotLogIn() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()
        viewModel.onIntent(LoginIntent.CaptchaCancelled)

        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
        advanceUntilIdle()

        assertEquals(listOf(firstCall), repo.calls)
    }

    @Test
    fun captchaToken_twiceInARow_resendsOnce() = runTest(mainDispatcherRule.testDispatcher) {
        loginUntilCaptchaRequired()

        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
        viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-2"))
        runCurrent()

        assertEquals(listOf(firstCall, LoginCall("jay", "secret", "token-1")), repo.calls)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }

    @Test
    fun login_afterCaptchaRejected_startsWithoutTokenAndCanAskForCaptchaAgain() =
        runTest(mainDispatcherRule.testDispatcher) {
            loginUntilCaptchaRequired()
            repo.queuedResults.add(LoginResult.CaptchaRequired("site-key"))
            viewModel.onIntent(LoginIntent.CaptchaTokenReceived("token-1"))
            advanceUntilIdle()
            assertEquals(LoginError.CaptchaRejected, viewModel.uiState.value.error)

            repo.queuedResults.add(LoginResult.CaptchaRequired("site-key"))
            viewModel.onIntent(LoginIntent.LoginClicked)
            advanceUntilIdle()

            assertEquals(3, repo.calls.size)
            assertEquals(firstCall, repo.calls.last())
            assertEquals(LoginAwaitingCaptcha("site-key", "jay", "secret"), viewModel.uiState.value.loginAwaitingCaptcha)
            assertNull(viewModel.uiState.value.error)
        }
}
