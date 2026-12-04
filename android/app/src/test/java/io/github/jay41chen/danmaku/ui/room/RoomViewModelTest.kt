package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.FakeRoomRepository
import io.github.jay41chen.danmaku.MainDispatcherRule
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RoomViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repo = FakeRoomRepository()
    private val detail = RoomDetail(Room("a1", "聊天室"), "jay", Instant.parse("2026-12-04T01:02:03Z"))

    // init 就會 load，所以每個 test 在 runTest 內才建立
    private fun newViewModel() = RoomViewModel("a1", GetRoomUseCase(repo))

    // API 還沒回來 → Loading，且用 publicId 打了一次
    @Test
    fun init_beforeResponse_isLoading() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()

        assertEquals(RoomUiState.Loading, viewModel.uiState.value)
        assertEquals(listOf("a1"), repo.roomCalls)
    }

    // 成功 → Loaded(detail)
    @Test
    fun success_showsLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeRoom(RoomResult.Success(detail))
        advanceUntilIdle()

        assertEquals(RoomUiState.Loaded(detail), viewModel.uiState.value)
    }

    // 房間不存在 → NotFound
    @Test
    fun notFound_showsNotFound() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeRoom(RoomResult.NotFound)
        advanceUntilIdle()

        assertEquals(RoomUiState.NotFound, viewModel.uiState.value)
    }

    // 其他失敗 → Error
    @Test
    fun failure_showsError() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()

        assertEquals(RoomUiState.Error, viewModel.uiState.value)
    }

    // Error 後 retry：請求進行中回到 Loading，成功後 Loaded
    @Test
    fun retry_fromError_showsLoadingThenLoaded() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()
        repo.completeRoom(RoomResult.Failure(ApiError.NetworkError))
        advanceUntilIdle()
        assertEquals(RoomUiState.Error, viewModel.uiState.value)

        viewModel.retry()
        runCurrent()

        assertEquals(RoomUiState.Loading, viewModel.uiState.value)
        assertEquals(2, repo.roomCalls.size)

        repo.completeRoom(RoomResult.Success(detail))
        advanceUntilIdle()

        assertEquals(RoomUiState.Loaded(detail), viewModel.uiState.value)
    }

    // 請求進行中 retry 不會多打一次
    @Test
    fun retry_whileLoading_doesNotCallAgain() = runTest(mainDispatcherRule.testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()

        viewModel.retry()
        runCurrent()

        assertEquals(1, repo.roomCalls.size)
        assertEquals(RoomUiState.Loading, viewModel.uiState.value)
    }
}
