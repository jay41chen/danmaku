package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import io.github.jay41chen.danmaku.domain.usecase.LoginUseCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

// 每次 login 呼叫都記錄參數，並卡在 deferred 上，等測試手動 complete
private class FakeAuthRepository : AuthRepository {
    val calls = mutableListOf<Pair<String, String>>()
    var pending = CompletableDeferred<LoginResult>()

    override suspend fun login(username: String, password: String): LoginResult {
        calls += username to password
        return pending.await()
    }

    override suspend fun me(): ApiResult<User> = error("not used in this test")

    override suspend fun logout() {}

    // 完成目前這次 call，並換一個新的 deferred 給下一次
    fun complete(result: LoginResult) {
        pending.complete(result)
        pending = CompletableDeferred()
    }
}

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

    // 請求進行中 isLoading 要是 true，完成後才 false；
    // 防 Q779 bug：finally 寫在 launch 外面，導致 isLoading 立刻變 false
    @Test
    fun login_whileRequestInFlight_isLoadingTrue() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
        runCurrent()

        assertEquals(true, viewModel.uiState.value.isLoading)
        assertEquals(listOf("jay" to "secret"), repo.calls)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()

        assertEquals(false, viewModel.uiState.value.isLoading)
    }

    // 成功：設定 loggedInUser，error 為 null，isLoading 為 false
    @Test
    fun login_success_setsLoggedInUser() = runTest(mainDispatcherRule.testDispatcher) {
        typeCredentials()
        viewModel.onLogin()
        runCurrent()
        repo.complete(LoginResult.Success(User(1, "Jay")))
        advanceUntilIdle()

        assertEquals(
            LoginUiState(
                username = "jay",
                password = "secret",
                isLoading = false,
                error = null,
                loggedInUser = User(1, "Jay"),
            ),
            viewModel.uiState.value,
        )
    }

    // 失敗：設定 error，loggedInUser 為 null，isLoading 為 false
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
                isLoading = false,
                error = LoginResult.InvalidCredentials,
                loggedInUser = null,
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

        assertEquals(true, viewModel.uiState.value.isLoading)
        assertEquals(null, viewModel.uiState.value.error)

        repo.complete(LoginResult.InvalidCredentials)
        advanceUntilIdle()
    }
}
