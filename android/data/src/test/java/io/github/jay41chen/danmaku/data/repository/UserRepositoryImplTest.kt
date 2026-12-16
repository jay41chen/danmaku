package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.InMemoryAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.account
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// 用 InMemoryAccountLocalDataSource 驅動帳號清單；訂閱都放在 backgroundScope
// backgroundScope 的工作不會被 advanceUntilIdle 執行（它只等前景工作），所以推進一律用 runCurrent
@OptIn(ExperimentalCoroutinesApi::class)
class UserRepositoryImplTest {

    private val source = InMemoryAccountLocalDataSource()
    private val jay = User(1, "user1")
    private val amy = User(2, "user2")

    private fun newRepo() = UserRepositoryImpl(source)

    // 在 backgroundScope 收集 accountState 的所有發出值
    private fun TestScope.collectAll(repo: UserRepositoryImpl): MutableList<AccountState> {
        val values = mutableListOf<AccountState>()
        backgroundScope.launch { repo.accountState.collect { values += it } }
        runCurrent()
        return values
    }

    // 沒有帳號 → Guest
    @Test
    fun noAccounts_emitsGuest() = runTest {
        val values = collectAll(newRepo())

        assertEquals(listOf<AccountState>(AccountState.Guest), values)
    }

    // 有帳號 → Loaded(第一個帳號的 user)
    @Test
    fun hasAccounts_emitsLoadedWithFirstAccount() = runTest {
        source.set(account(1), account(2))
        val values = collectAll(newRepo())

        assertEquals(listOf<AccountState>(AccountState.LoggedIn(jay)), values)
    }

    // 先是訪客再登入 → Guest、Loaded
    @Test
    fun guestThenAccountAdded_emitsGuestThenLoaded() = runTest {
        val values = collectAll(newRepo())

        source.set(account(1))
        runCurrent()

        assertEquals(listOf(AccountState.Guest, AccountState.LoggedIn(jay)), values)
    }

    // 切換帳號（清單第一個換人）→ 發出新的 Loaded
    @Test
    fun switchAccount_emitsLoadedOfNewFirst() = runTest {
        source.set(account(1), account(2))
        val values = collectAll(newRepo())

        source.set(account(2), account(1))
        runCurrent()

        assertEquals(listOf(AccountState.LoggedIn(jay), AccountState.LoggedIn(amy)), values)
    }

    // 全部移除 → Guest
    @Test
    fun allAccountsRemoved_emitsGuest() = runTest {
        source.set(account(1))
        val values = collectAll(newRepo())

        source.set()
        runCurrent()

        assertEquals(AccountState.Guest, values.last())
    }

    // refresh 只換 token（同一個人）→ 不重複發出同樣的 Loaded
    @Test
    fun tokenRefreshedForSameUser_doesNotEmitAgain() = runTest {
        source.set(account(1, access = "old"))
        val values = collectAll(newRepo())

        source.set(account(1, access = "new"))
        runCurrent()

        assertEquals(listOf<AccountState>(AccountState.LoggedIn(jay)), values)
    }

    // 兩個訂閱者共用同一份結果
    @Test
    fun twoSubscribers_shareResult() = runTest {
        source.set(account(1))
        val repo = newRepo()
        val first = collectAll(repo)
        val second = collectAll(repo)

        assertEquals(AccountState.LoggedIn(jay), first.lastOrNull())
        assertEquals(AccountState.LoggedIn(jay), second.lastOrNull())
    }

    // 已經有值之後才訂閱 → 第一個值就是目前的 Loaded
    @Test
    fun lateSubscriber_getsCurrentValueImmediately() = runTest {
        source.set(account(1))
        val repo = newRepo()
        collectAll(repo)

        val late = collectAll(repo)

        assertEquals(AccountState.LoggedIn(jay), late.firstOrNull())
    }

    // 所有訂閱者離開再回來，直接拿到目前值（UserRepositoryImpl 是無狀態推導，每次訂閱都從資料源重新取）
    @Test
    fun allCollectorsLeaveAndReturn_getsCurrentValue() = runTest {
        source.set(account(1))
        val repo = newRepo()
        val firstJob = backgroundScope.launch { repo.accountState.collect { } }
        runCurrent()
        firstJob.cancel()
        runCurrent()

        val values = collectAll(repo)

        assertEquals(listOf<AccountState>(AccountState.LoggedIn(jay)), values)
    }

    // accounts：依清單順序給所有帳號的 user
    @Test
    fun accounts_emitsUsersInListOrder() = runTest {
        source.set(account(2), account(1))
        val result = mutableListOf<List<User>>()
        val repo = newRepo()
        backgroundScope.launch { repo.accounts.collect { result += it } }
        runCurrent()

        source.set(account(1), account(2))
        runCurrent()

        assertEquals(listOf(listOf(amy, jay), listOf(jay, amy)), result)
    }
}
