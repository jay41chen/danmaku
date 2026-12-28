package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.FakeAuthRepository
import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.FakeUserRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountStateUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePopularRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.SwitchAccountUseCase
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
    private val userRepo = FakeUserRepository()
    private val user = User(1, "Jay")

    private fun newViewModel(
        popular: Flow<ApiResult<List<PopularRoom>>> = emptyFlow(),
    ) = HomeViewModel(
        ObserveAccountStateUseCase(userRepo),
        LogoutUseCase(repo),
        ObserveRoomsUseCase(FakeRoomRepository()),
        ObservePopularRoomsUseCase(FakeRoomRepository(popular)),
        ObserveAccountsUseCase(userRepo),
        SwitchAccountUseCase(repo),
    )

    // uiState 是 stateIn(Lazily)，要等第一個 collector 出現才開始收集上游；
    // 所以每個 uiState 測試都先在 backgroundScope 開 collector
    private fun TestScope.collectUiState(viewModel: HomeViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        runCurrent()
    }

    // accountState 是 Guest → Guest
    @Test
    fun guest_showsGuest() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.Guest
        val viewModel = newViewModel()
        collectUiState(viewModel)

        assertEquals(HomeUiState.Guest, viewModel.uiState.value)
    }

    // accountState 是 LoggedIn(user) → Loaded(user, accounts)
    @Test
    fun loaded_showsLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.LoggedIn(user)
        userRepo.accountList.value = listOf(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)

        assertEquals(HomeUiState.Loaded(user, listOf(user)), viewModel.uiState.value)
    }

    // Loaded 帶著本機所有帳號，之後帳號清單改變也會更新
    @Test
    fun loaded_carriesAccounts_andFollowsChanges() = runTest(mainDispatcherRule.testDispatcher) {
        val other = User(2, "Amy")
        userRepo.current.value = AccountState.LoggedIn(user)
        userRepo.accountList.value = listOf(user, other)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        assertEquals(HomeUiState.Loaded(user, listOf(user, other)), viewModel.uiState.value)

        userRepo.accountList.value = listOf(user)
        runCurrent()

        assertEquals(HomeUiState.Loaded(user, listOf(user)), viewModel.uiState.value)
    }

    // switchAccount 把 userId 交給 use case
    @Test
    fun switchAccount_callsRepositoryWithUserId() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()

        viewModel.onIntent(HomeIntent.AccountSelected(2L))
        advanceUntilIdle()

        assertEquals(listOf(2L), repo.switchCalls)
    }

    // accountState 之後改變，uiState 也跟著變（Loaded → Guest）
    @Test
    fun followsAccountStateChanges() = runTest(mainDispatcherRule.testDispatcher) {
        userRepo.current.value = AccountState.LoggedIn(user)
        userRepo.accountList.value = listOf(user)
        val viewModel = newViewModel()
        collectUiState(viewModel)
        assertEquals(HomeUiState.Loaded(user, listOf(user)), viewModel.uiState.value)

        userRepo.current.value = AccountState.Guest
        runCurrent()

        assertEquals(HomeUiState.Guest, viewModel.uiState.value)
    }

    // logout 只呼叫 repository 一次
    @Test
    fun logout_callsRepositoryOnce() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()

        viewModel.onIntent(HomeIntent.LogoutClicked)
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
