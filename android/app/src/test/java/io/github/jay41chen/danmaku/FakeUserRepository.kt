package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.domain.repository.UserRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

// ViewModel 測試共用：測試直接設 current 來模擬各種 currentUser 狀態
class FakeUserRepository : UserRepository {
    val current = MutableStateFlow<CurrentUser>(CurrentUser.Guest)
    override val currentUser: Flow<CurrentUser> = current

    val accountList = MutableStateFlow<List<User>>(emptyList())
    override val accounts: Flow<List<User>> = accountList
}
