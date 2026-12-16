package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.coroutines.flow.Flow

interface UserRepository {
    // 目前使用中帳號的狀態，從本機帳號清單推導；所有畫面共用同一份結果；HomeViewModel 等畫面訂閱
    val accountState: Flow<AccountState>

    // 本機所有帳號（最近使用的在最前面，第一個就是目前使用中的）；給帳號切換選單用
    val accounts: Flow<List<User>>
}
