package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

// ViewModel 測試共用：測試直接設 current 來模擬各種 accountState 狀態
class FakeUserRepository : UserRepository {
    val current = MutableStateFlow<AccountState>(AccountState.Guest)
    override val accountState: Flow<AccountState> = current

    val accountList = MutableStateFlow<List<User>>(emptyList())
    override val accounts: Flow<List<User>> = accountList
}
