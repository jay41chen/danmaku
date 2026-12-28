package io.github.jay41chen.danmaku.domain.usecase

import org.junit.Assert.assertSame
import kotlinx.coroutines.flow.emptyFlow
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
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
//   | accountState           | roomMessages 的 selfId        |
//   | LoggedIn(user)         | user.id                       |
//   | Guest                  | null                          |
//   身分（selfId）改變 → 取消舊的訂閱、用新的 selfId 重新訂閱；selfId 沒變（例如只有 username 變）→ 不重新訂閱
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveRoomMessagesUseCaseTest {

    // 用 MutableStateFlow 模擬 accountState；測試直接改 current
    private class FakeUserRepository(initial: AccountState) : UserRepository {
        val current = MutableStateFlow(initial)
        override val accountState: Flow<AccountState> = current

        override val accounts: Flow<List<User>> = MutableStateFlow(emptyList())
    }

    // 記錄每次 roomMessages 的 (publicId, selfId)，每次 call 回一條新的 flow（flows[i] 是第 i 次 call 的）
    private class FakeMessageRepository : MessageRepository {
        val calls = mutableListOf<Pair<String, Long?>>()
        val flows = mutableListOf<MutableSharedFlow<RoomMessagesState>>()

        val commandFlows = mutableListOf<Flow<RoomMessagesCommand>>()

        override fun roomMessages(
            publicId: String,
            selfId: Long?,
            commands: Flow<RoomMessagesCommand>,
        ): Flow<RoomMessagesState> {
            calls += publicId to selfId
            commandFlows += commands
            val flow = MutableSharedFlow<RoomMessagesState>()
            flows += flow
            return flow
        }

        override suspend fun send(publicId: String, content: String, ownerUserId: Long): Unit = error("not used")

        override suspend fun resend(key: String): Unit = error("not used")

        override suspend fun discard(key: String): Unit = error("not used")

        override fun pendingSends(publicId: String, userId: Long?): Flow<List<PendingSend>> = error("not used")
    }

    private val messageRepo = FakeMessageRepository()

    private fun useCase(initial: AccountState) =
        ObserveRoomMessagesUseCase(messageRepo, FakeUserRepository(initial).also { userRepo = it })

    private lateinit var userRepo: FakeUserRepository

    private fun user(id: Long, name: String = "u$id") = AccountState.LoggedIn(User(id, name))

    private val result = RoomMessagesState.Loaded(emptyList())

    @Test
    fun loaded_callsWithUserIdAndForwardsEmissions() = runTest {
        val received = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { useCase(user(7)).execute("p1", emptyFlow()).collect { received += it } }
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L), messageRepo.calls)
        messageRepo.flows[0].emit(result)
        runCurrent()
        assertEquals(listOf<RoomMessagesState>(result), received)
    }

    @Test
    fun guest_callsWithNull() = runTest {
        backgroundScope.launch { useCase(AccountState.Guest).execute("p1", emptyFlow()).collect { } }
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to null), messageRepo.calls)
    }

    @Test
    fun identityChange_resubscribesAndOldFlowNoLongerForwarded() = runTest {
        val received = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { useCase(user(7)).execute("p1", emptyFlow()).collect { received += it } }
        runCurrent()

        userRepo.current.value = AccountState.Guest
        runCurrent()
        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L, "p1" to null), messageRepo.calls)

        // 舊的（第一次 call 的）flow 已被取消：沒有訂閱者，emit 不會被轉出；新的 flow 才會
        messageRepo.flows[0].emit(result)
        val second = RoomMessagesState.NotFound
        messageRepo.flows[1].emit(second)
        runCurrent()

        assertEquals(listOf<RoomMessagesState>(second), received)
    }

    @Test
    fun sameIdDifferentUsername_calledOnce() = runTest {
        backgroundScope.launch { useCase(user(7, "a")).execute("p1", emptyFlow()).collect { } }
        runCurrent()

        userRepo.current.value = user(7, "b")
        runCurrent()

        assertEquals(listOf<Pair<String, Long?>>("p1" to 7L), messageRepo.calls)
    }

    // commands 原樣交給 repository
    @Test
    fun commands_passedThrough() = runTest {
        val commands = MutableSharedFlow<RoomMessagesCommand>()
        backgroundScope.launch { useCase(user(7)).execute("p1", commands).collect { } }
        runCurrent()

        assertSame(commands, messageRepo.commandFlows.single())
    }
}
