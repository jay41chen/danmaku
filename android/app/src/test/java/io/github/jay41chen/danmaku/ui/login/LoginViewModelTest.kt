package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.FakeAuthRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.LoginUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeAuthRepository()
    private val viewModel = LoginViewModel(LoginUseCase(repo))

    private fun typeCredentials() {
        viewModel.onUsernameChange("jay")
        viewModel.onPasswordChange("secret")
    }

    // 初始狀態是預設的空 LoginUiState
    @Test
    fun initialState_isEmpty() {
        assertEquals(LoginUiState(), viewModel.uiState.value)
    }

    // 輸入帳號密碼後 state 對應更新，其他欄位不動
    @Test
    fun onUsernameAndPasswordChange_updateState() {
        typeCredentials()
        assertEquals(LoginUiState(username = "jay", password = "secret"), viewModel.uiState.value)
    }

    // 請求進行中 isSubmitting 要是 true，完成後才 false；
    // 防 Q779 bug：finally 寫在 launch 外面，導致 isSubmitting 立刻變 false
    @Test
    fun login_whileRequestInFlight_isSubmittingTrue() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
        runCurrent()

        assertEquals(true, viewModel.uiState.value.isSubmitting)
        assertEquals(listOf("jay" to "secret"), repo.calls)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()

        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 成功：loginSucceeded 變 true；失敗時不會變（見 login_failure_setsError）
    @Test
    fun login_success_leavesNoErrorAndStopsLoading() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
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
        viewModel.onLogin()
        runCurrent()
        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()

        assertEquals(
            LoginUiState(
                username = "jay",
                password = "secret",
                isSubmitting = false,
                error = LoginResult.InvalidCredentials,
            ),
            viewModel.uiState.value,
        )
    }

    // 載入中重複點擊只會打一次 repository
    @Test
    fun login_tappedTwiceWhileLoading_callsRepositoryOnce() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
        runCurrent()
        viewModel.onLogin()
        runCurrent()

        assertEquals(1, repo.calls.size)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }

    // 帳號空白時 onLogin 不送（IME Done 也會走這裡）
    @Test
    fun login_blankUsername_doesNotCallRepository() = runTest(mainDispatcherRule.testDispatcher) {
        viewModel.onPasswordChange("secret")
        viewModel.onLogin()
        runCurrent()

        assertEquals(0, repo.calls.size)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 密碼空白時 onLogin 不送
    @Test
    fun login_blankPassword_doesNotCallRepository() = runTest(mainDispatcherRule.testDispatcher) {
        viewModel.onUsernameChange("jay")
        viewModel.onLogin()
        runCurrent()

        assertEquals(0, repo.calls.size)
        assertEquals(false, viewModel.uiState.value.isSubmitting)
    }

    // 再次登入時，上一次的 error 要在請求進行中就被清掉
    @Test
    fun login_again_clearsPreviousError() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
        runCurrent()
        repo.complete(LoginResult.NetworkError)
        advanceUntilIdle()
        assertEquals(LoginResult.NetworkError, viewModel.uiState.value.error)

        viewModel.onLogin()
        runCurrent()

        assertEquals(true, viewModel.uiState.value.isSubmitting)
        assertEquals(null, viewModel.uiState.value.error)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }
}
