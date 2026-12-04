package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.FakeAuthRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.GetCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePopularRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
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
    private fun newViewModel(
        popular: Flow<ApiResult<List<PopularRoom>>> = emptyFlow(),
    ) = HomeViewModel(
        GetCurrentUserUseCase(repo),
        LogoutUseCase(repo),
        ObserveRoomsUseCase(FakeRoomRepository()),
        ObservePopularRoomsUseCase(FakeRoomRepository(popular)),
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

    private val roomsA = listOf(PopularRoom(Room("a", "A"), 3))
    private val roomsB = listOf(PopularRoom(Room("b", "B"), 9), PopularRoom(Room("a", "A"), 1))

    // stateIn(WhileSubscribed) 要有 subscriber 上游才會跑，所以先開一個 collector
    private fun TestScope.collectPopular(viewModel: HomeViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.popularRooms.collect { }
        }
        runCurrent()
    }

    // 還沒有任何結果 → Hidden
    @Test
    fun popular_initial_isHidden() = runTest(mainDispatcherRule.testDispatcher) {
        val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
        val viewModel = newViewModel(source)
        collectPopular(viewModel)

        assertEquals(PopularRoomsUiState.Hidden, viewModel.popularRooms.value)
    }

    // 第一次就失敗 → 仍是 Hidden
    @Test
    fun popular_firstFailure_staysHidden() = runTest(mainDispatcherRule.testDispatcher) {
        val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
        val viewModel = newViewModel(source)
        collectPopular(viewModel)

        source.emit(ApiResult.Failure(ApiError.NetworkError))
        runCurrent()

        assertEquals(PopularRoomsUiState.Hidden, viewModel.popularRooms.value)
    }

    // 成功 → Loaded(該 list)
    @Test
    fun popular_success_isLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
        val viewModel = newViewModel(source)
        collectPopular(viewModel)

        source.emit(ApiResult.Success(roomsA))
        runCurrent()

        assertEquals(PopularRoomsUiState.Loaded(roomsA), viewModel.popularRooms.value)
    }

    // 成功後失敗 → 保留上一份 Loaded（核心規格）
    @Test
    fun popular_failureAfterSuccess_keepsPreviousLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
        val viewModel = newViewModel(source)
        collectPopular(viewModel)

        source.emit(ApiResult.Success(roomsA))
        runCurrent()
        source.emit(ApiResult.Failure(ApiError.NetworkError))
        runCurrent()

        assertEquals(PopularRoomsUiState.Loaded(roomsA), viewModel.popularRooms.value)
    }

    // 成功後再成功 → 更新為新的 list
    @Test
    fun popular_secondSuccess_updatesList() = runTest(mainDispatcherRule.testDispatcher) {
        val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
        val viewModel = newViewModel(source)
        collectPopular(viewModel)

        source.emit(ApiResult.Success(roomsA))
        runCurrent()
        source.emit(ApiResult.Success(roomsB))
        runCurrent()

        assertEquals(PopularRoomsUiState.Loaded(roomsB), viewModel.popularRooms.value)
    }

    // 5 秒內重新訂閱（旋轉）不重啟上游；離開超過 5 秒上游停止、保留最後的 Loaded、再訂閱才重啟
    @Test
    fun popular_resubscribeWithin5s_doesNotRestart_after5s_restarts() =
        runTest(mainDispatcherRule.testDispatcher) {
            var subscriptions = 0
            val source = MutableSharedFlow<ApiResult<List<PopularRoom>>>()
            val viewModel = newViewModel(source.onStart { subscriptions++ })

            val jobA = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.popularRooms.collect { }
            }
            runCurrent()
            assertEquals(1, subscriptions)
            source.emit(ApiResult.Success(roomsA))
            runCurrent()
            assertEquals(PopularRoomsUiState.Loaded(roomsA), viewModel.popularRooms.value)

            // 旋轉：離開 4_999 ms 內回來，上游不重啟
            jobA.cancel()
            advanceTimeBy(4_999)
            val jobB = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.popularRooms.collect { }
            }
            runCurrent()
            assertEquals(1, subscriptions)
            assertEquals(PopularRoomsUiState.Loaded(roomsA), viewModel.popularRooms.value)

            // 離開超過 5 秒：上游停止，但 StateFlow 保留最後的值
            jobB.cancel()
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(1, subscriptions)
            assertEquals(PopularRoomsUiState.Loaded(roomsA), viewModel.popularRooms.value)

            // 再訂閱：上游重啟
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.popularRooms.collect { }
            }
            runCurrent()
            assertEquals(2, subscriptions)
        }
}
