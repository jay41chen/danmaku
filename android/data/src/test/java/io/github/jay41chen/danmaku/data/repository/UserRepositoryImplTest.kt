package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// 用 fake AuthRepository 驅動登入狀態與 /me 的完成時機；application scope 用 backgroundScope
// backgroundScope 的工作不會被 advanceUntilIdle 執行（它只等前景工作），所以推進一律用 runCurrent
@OptIn(ExperimentalCoroutinesApi::class)
class UserRepositoryImplTest {

    // isLoggedIn 用 SharedFlow（不是 StateFlow），這樣才能重複發出同樣的 true；
    // me() 卡在每次 call 各自的 deferred 上，等測試手動 complete
    private class FakeAuth : AuthRepository {
        val loggedIn = MutableSharedFlow<Boolean>(replay = 1)
        override val isLoggedIn: Flow<Boolean> = loggedIn

        var meCalls = 0
            private set
        private val pendingMe = mutableListOf<CompletableDeferred<ApiResult<User>>>()

        override suspend fun me(): ApiResult<User> {
            meCalls++
            val deferred = CompletableDeferred<ApiResult<User>>()
            pendingMe += deferred
            return deferred.await()
        }

        // 完成最近一次 me call
        fun completeMe(result: ApiResult<User>) {
            pendingMe.last().complete(result)
        }

        override suspend fun login(username: String, password: String): LoginResult =
            throw UnsupportedOperationException()

        override suspend fun logout() = throw UnsupportedOperationException()
    }

    private val user = User(1, "Jay")
    private val auth = FakeAuth()

    private fun TestScope.newRepo() = UserRepositoryImpl(auth, backgroundScope)

    // 在 backgroundScope 收集 currentUser 的所有發出值
    private fun TestScope.collectAll(repo: UserRepositoryImpl): MutableList<CurrentUser> {
        val values = mutableListOf<CurrentUser>()
        backgroundScope.launch { repo.currentUser.collect { values += it } }
        runCurrent()
        return values
    }

    // 沒登入 → 只有 Guest，不打 /me
    @Test
    fun notLoggedIn_emitsGuest_withoutCallingMe() = runTest {
        auth.loggedIn.emit(false)
        val values = collectAll(newRepo())
        runCurrent()

        assertEquals(listOf<CurrentUser>(CurrentUser.Guest), values)
        assertEquals(0, auth.meCalls)
    }

    // 登入 → Loading，/me 成功 → Loaded
    @Test
    fun loggedIn_emitsLoadingThenLoaded() = runTest {
        auth.loggedIn.emit(true)
        val values = collectAll(newRepo())
        runCurrent()
        assertEquals(listOf<CurrentUser>(CurrentUser.Loading), values)

        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        assertEquals(listOf(CurrentUser.Loading, CurrentUser.Loaded(user)), values)
        assertEquals(1, auth.meCalls)
    }

    // 登入但 /me 失敗 → Loading 再 Failed(error)
    @Test
    fun loggedIn_meFails_emitsLoadingThenFailed() = runTest {
        auth.loggedIn.emit(true)
        val values = collectAll(newRepo())
        runCurrent()

        auth.completeMe(ApiResult.Failure(ApiError.NetworkError))
        runCurrent()

        assertEquals(listOf(CurrentUser.Loading, CurrentUser.Failed(ApiError.NetworkError)), values)
    }

    // 先是訪客再登入 → Guest、Loading、Loaded，/me 只打一次
    @Test
    fun guestThenLogin_emitsGuestLoadingLoaded() = runTest {
        auth.loggedIn.emit(false)
        val values = collectAll(newRepo())
        runCurrent()

        auth.loggedIn.emit(true)
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        assertEquals(
            listOf(CurrentUser.Guest, CurrentUser.Loading, CurrentUser.Loaded(user)),
            values,
        )
        assertEquals(1, auth.meCalls)
    }

    // /me 還在進行中就登出，之後 /me 才完成 → 最後是 Guest，Guest 之後不會再發出 Loaded
    @Test
    fun logoutWhileMeInFlight_resultDoesNotOverrideGuest() = runTest {
        auth.loggedIn.emit(true)
        val values = collectAll(newRepo())
        runCurrent()

        auth.loggedIn.emit(false)
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        // 舊的 /me 被取消，整段只有 Loading → Guest，任何位置都沒有 Loaded
        assertEquals(listOf(CurrentUser.Loading, CurrentUser.Guest), values)
    }

    // Loaded 之後登出 → Guest
    @Test
    fun loadedThenLogout_emitsGuest() = runTest {
        auth.loggedIn.emit(true)
        val values = collectAll(newRepo())
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        auth.loggedIn.emit(false)
        runCurrent()

        assertEquals(CurrentUser.Guest, values.last())
    }

    // 同一個登入期間 isLoggedIn 重複發出 true（例如 refresh 換 token）→ 不重打 /me、不會又發出 Loading
    @Test
    fun duplicateTrue_doesNotRefetch() = runTest {
        auth.loggedIn.emit(true)
        val values = collectAll(newRepo())
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        auth.loggedIn.emit(true)
        runCurrent()

        assertEquals(1, auth.meCalls)
        assertEquals(listOf(CurrentUser.Loading, CurrentUser.Loaded(user)), values)
    }

    // 兩個訂閱者共用同一份結果，/me 只打一次
    @Test
    fun twoSubscribers_shareOneFetch() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        val first = collectAll(repo)
        val second = collectAll(repo)
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        assertEquals(1, auth.meCalls)
        assertEquals(CurrentUser.Loaded(user), first.lastOrNull())
        assertEquals(CurrentUser.Loaded(user), second.lastOrNull())
    }

    // 已經 Loaded 之後才訂閱 → 第一個值就是 Loaded，不重打 /me
    @Test
    fun lateSubscriber_getsLoadedImmediately() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        collectAll(repo)
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        val late = collectAll(repo)
        runCurrent()

        assertEquals(CurrentUser.Loaded(user), late.firstOrNull())
        assertEquals(1, auth.meCalls)
    }

    // 沒有任何訂閱者：建立 repo、發出 true 都不會打 /me
    @Test
    fun noSubscriber_doesNotCallMe() = runTest {
        newRepo()
        auth.loggedIn.emit(true)
        runCurrent()

        assertEquals(0, auth.meCalls)
    }

    // Failed 後 retry → Loading → Loaded，/me 共打兩次
    @Test
    fun retry_fromFailed_loadsAgain() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        val values = collectAll(repo)
        runCurrent()
        auth.completeMe(ApiResult.Failure(ApiError.NetworkError))
        runCurrent()

        repo.retry()
        runCurrent()
        assertEquals(CurrentUser.Loading, values.last())
        assertEquals(2, auth.meCalls)

        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        assertEquals(CurrentUser.Loaded(user), values.last())
        assertEquals(2, auth.meCalls)
    }

    // /me 進行中 retry → 不重打
    @Test
    fun retry_whileLoading_doesNotRefetch() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        collectAll(repo)
        runCurrent()

        repo.retry()
        runCurrent()

        assertEquals(1, auth.meCalls)
    }

    // 訪客 retry → 維持 Guest，不打 /me
    @Test
    fun retry_asGuest_staysGuest() = runTest {
        auth.loggedIn.emit(false)
        val repo = newRepo()
        val values = collectAll(repo)
        runCurrent()

        repo.retry()
        runCurrent()

        // retry 不能讓 Guest 再發出一次
        assertEquals(listOf<CurrentUser>(CurrentUser.Guest), values)
        assertEquals(0, auth.meCalls)
    }

    // 守住刻意選用的 SharingStarted.Lazily：所有訂閱者離開再回來，不重打 /me、也不會再發出 Loading
    @Test
    fun allCollectorsLeaveAndReturn_noRefetch() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        val firstJob = backgroundScope.launch { repo.currentUser.collect { } }
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        firstJob.cancel()
        runCurrent()

        val values = collectAll(repo)
        runCurrent()

        assertEquals(listOf<CurrentUser>(CurrentUser.Loaded(user)), values)
        assertEquals(1, auth.meCalls)
    }

    // Loaded 時 retry → 不重打，值維持 Loaded
    @Test
    fun retry_whenLoaded_isNoOp() = runTest {
        auth.loggedIn.emit(true)
        val repo = newRepo()
        val values = collectAll(repo)
        runCurrent()
        auth.completeMe(ApiResult.Success(user))
        runCurrent()

        repo.retry()
        runCurrent()

        assertEquals(1, auth.meCalls)
        assertEquals(CurrentUser.Loaded(user), values.last())
    }
}
