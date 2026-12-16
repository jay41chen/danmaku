package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

// 「目前使用中帳號」直接從本機帳號清單推導（第一個帳號 = 目前使用中，不打 /me），切換、登出、登入後自動更新（ADR 0028 / U）。
// 清單的 single source of truth 是 AccountLocalDataSource（記憶體，@Singleton），這裡只是無狀態的推導，所以不需要自己 shareIn；
// 本機資料源讀磁碟失敗時已經當成空清單，這裡不會有讀取失敗的狀態
internal class UserRepositoryImpl @Inject constructor(
    private val localSource: AccountLocalDataSource,
) : UserRepository {
    override val accountState: Flow<AccountState> =
        localSource.current
            .map { account ->
                if (account == null) AccountState.Guest else AccountState.LoggedIn(account.user)
            }
            .distinctUntilChanged()

    override val accounts: Flow<List<User>> =
        localSource.accounts.map { list -> list.map { it.user } }.distinctUntilChanged()
}
