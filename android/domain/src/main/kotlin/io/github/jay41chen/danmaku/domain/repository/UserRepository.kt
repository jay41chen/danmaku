package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.CurrentUser
import kotlinx.coroutines.flow.Flow

interface UserRepository {
    // 目前登入者的狀態，跟著 AuthRepository.isLoggedIn 走；所有畫面共用同一份結果；HomeViewModel 等畫面訂閱
    val currentUser: Flow<CurrentUser>

    // 重打 /me；只有目前值是 Failed 時才會重打，其他狀態什麼都不做；HomeViewModel 的重試按鈕呼叫
    fun retry()
}
