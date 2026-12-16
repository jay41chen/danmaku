package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Test

class ExpiredLoginUseCaseTest {
    private class FakeRepo : AuthRepository {
        val expired = MutableStateFlow<ExpiredLogin?>(null)
        val dismissed = mutableListOf<Long>()
        override val expiredLogin: StateFlow<ExpiredLogin?> = expired
        override val isLoggedIn: Flow<Boolean> = flowOf(true)
        override fun dismissExpiredLogin(userId: Long) {
            dismissed += userId
        }
        override suspend fun login(username: String, password: String): LoginResult = error("unused")
        override suspend fun switchAccount(userId: Long) = error("unused")
        override suspend fun logout() = error("unused")
    }

    @Test
    fun observe_returnsRepositoryStateFlow() {
        val repo = FakeRepo()
        repo.expired.value = ExpiredLogin(1, "A")
        assertEquals(ExpiredLogin(1, "A"), ObserveExpiredLoginUseCase(repo).run().value)
    }

    @Test
    fun dismiss_forwardsUserIdToRepository() {
        val repo = FakeRepo()
        DismissExpiredLoginUseCase(repo).run(5)
        assertEquals(listOf(5L), repo.dismissed)
    }
}
