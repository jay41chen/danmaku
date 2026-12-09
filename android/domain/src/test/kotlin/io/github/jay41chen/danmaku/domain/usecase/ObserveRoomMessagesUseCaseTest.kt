package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// ObserveRoomMessagesUseCase 的規格：
//   | currentUser            | roomMessages 的 selfId        |
//   | Loaded(user)           | user.id                       |
//   | Guest / Failed         | null                          |
//   | Loading                | 還不呼叫（等到不是 Loading）   |
//   身分（selfId）改變 → 取消舊的訂閱、用新的 selfId 重新訂閱；selfId 沒變（例如只有 username 變）→ 不重新訂閱
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveRoomMessagesUseCaseTest {

    // 用 MutableStateFlow 模擬 currentUser；測試直接改 current
    private class FakeUserRepository(initial: CurrentUser) : UserRepository {
        val current = MutableStateFlow(initial)
        override val currentUser: Flow<CurrentUser> = current

        override fun retry() = Unit
    }

    // 記錄每次 roomMessages 的 (publicId, selfId)，每次 call 回一條新的 flow（flows[i] 是第 i 次 call 的）
    private class FakeMessageRepository : MessageRepository {
        val calls = mutableListOf<Pair<String, Long?>>()
        val flows = mutableListOf<MutableSharedFlow<RoomMessagesResult>>()

        override fun roomMessages(publicId: String, selfId: Long?): Flow<RoomMessagesResult> {
            calls += publicId to selfId
            val flow = MutableSharedFlow<RoomMessagesResult>()
            flows += flow
            return flow
        }

        override suspend fun send(publicId: String, content: String): SendMessageResult =
            error("not used")
    }

    private val messageRepo = FakeMessageRepository()

    private fun useCase(initial: CurrentUser) =
        ObserveRoomMessagesUseCase(messageRepo, FakeUserRepository(initial).also { userRepo = it })

    private lateinit var userRepo: FakeUserRepository

    private fun user(id: Long, name: String = "u$id") = CurrentUser.Loaded(User(id, name))

    private val result = RoomMessagesResult.Success(emptyList())

    @Test
    fun loaded_callsWithUserIdAndForwardsEmissions() = runTest {
        val received = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { useCase(user(7)).run("p1").collect { received += it } }
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L), messageRepo.calls)
        messageRepo.flows[0].emit(result)
        runCurrent()
        assertEquals(listOf<RoomMessagesResult>(result), received)
    }

    @Test
    fun guest_callsWithNull() = runTest {
        backgroundScope.launch { useCase(CurrentUser.Guest).run("p1").collect { } }
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to null), messageRepo.calls)
    }

    @Test
    fun failed_callsWithNull() = runTest {
        backgroundScope.launch { useCase(CurrentUser.Failed(ApiError.NetworkError)).run("p1").collect { } }
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to null), messageRepo.calls)
    }

    @Test
    fun loading_notCalled_thenLoaded_calledOnce() = runTest {
        backgroundScope.launch { useCase(CurrentUser.Loading).run("p1").collect { } }
        runCurrent()
        assertEquals(emptyList<Pair<String, Long?>>(), messageRepo.calls)

        userRepo.current.value = user(7)
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L), messageRepo.calls)
    }

    @Test
    fun identityChange_resubscribesAndOldFlowNoLongerForwarded() = runTest {
        val received = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { useCase(user(7)).run("p1").collect { received += it } }
        runCurrent()

        userRepo.current.value = CurrentUser.Guest
        runCurrent()
        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L, "p1" to null), messageRepo.calls)

        // 舊的（第一次 call 的）flow 已被取消：沒有訂閱者，emit 不會被轉出；新的 flow 才會
        messageRepo.flows[0].emit(result)
        val second = RoomMessagesResult.NotFound
        messageRepo.flows[1].emit(second)
        runCurrent()

        assertEquals(listOf<RoomMessagesResult>(second), received)
    }

    @Test
    fun sameIdDifferentUsername_calledOnce() = runTest {
        backgroundScope.launch { useCase(user(7, "a")).run("p1").collect { } }
        runCurrent()

        userRepo.current.value = user(7, "b")
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L), messageRepo.calls)
    }
}
