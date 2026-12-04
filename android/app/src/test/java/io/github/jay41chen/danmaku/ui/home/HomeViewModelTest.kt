package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.FakeAuthRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.GetCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeAuthRepository()
    private val user = User(1, "Jay")

    // init 就會 loadUser，所以每個 test 在 runTest 內才建立
    private fun newViewModel() = HomeViewModel(
        GetCurrentUserUseCase(repo),
        LogoutUseCase(repo),
        ObserveRoomsUseCase(FakeRoomRepository()),
    )

    // /me 還沒回來 → Loading；成功 → Loaded(user)
    @Test
    fun init_loadsUser() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()

        assertEquals(HomeUiState.Loading, viewModel.uiState.value)
        assertEquals(1, repo.meCalls)

        repo.completeMe(ApiResult.Success(user))
        advanceUntilIdle()

        assertEquals(HomeUiState.Loaded(user), viewModel.uiState.value)
    }

    // 網路失敗 → Error
    @Test
    fun init_networkError_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeMe(ApiResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()

        assertEquals(HomeUiState.Error, viewModel.uiState.value)
    }

    // 401 → Error
    @Test
    fun init_unauthorized_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeMe(ApiResult.Failure(ApiError.Unauthorized))
        advanceUntilIdle()

        assertEquals(HomeUiState.Error, viewModel.uiState.value)
    }

    // Error 後 retry：請求進行中就要回到 Loading，成功後 Loaded
    @Test
    fun retry_fromError_showsLoadingThenLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeMe(ApiResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()
        assertEquals(HomeUiState.Error, viewModel.uiState.value)

        viewModel.retry()
        runCurrent()

        assertEquals(HomeUiState.Loading, viewModel.uiState.value)
        assertEquals(2, repo.meCalls)

        repo.completeMe(ApiResult.Success(user))
        advanceUntilIdle()

        assertEquals(HomeUiState.Loaded(user), viewModel.uiState.value)
    }

    // 請求進行中重複 retry 只會打一次 /me，最後狀態是那一次的結果
    @Test
    fun retry_whileInFlight_callsMeOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        viewModel.retry()
        runCurrent()

        assertEquals(1, repo.meCalls)
        assertEquals(HomeUiState.Loading, viewModel.uiState.value)

        repo.completeMe(ApiResult.Success(user))
        advanceUntilIdle()

        assertEquals(1, repo.meCalls)
        assertEquals(HomeUiState.Loaded(user), viewModel.uiState.value)
    }

    // logout 只呼叫 repository 一次
    @Test
    fun logout_callsRepositoryOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeMe(ApiResult.Success(user))
        advanceUntilIdle()

        viewModel.logout()
        advanceUntilIdle()

        assertEquals(1, repo.logoutCalls)
    }
}
