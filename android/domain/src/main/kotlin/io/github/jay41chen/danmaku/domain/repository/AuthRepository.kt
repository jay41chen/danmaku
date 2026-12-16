package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.model.LoginResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AuthRepository {
    // 本機有沒有帳號（登入、登出、refresh 失敗被移除時會發出新值）；session 層用它決定顯示 Login 或 Home
    val isLoggedIn: Flow<Boolean>

    // 登入成功會把該帳號放到清單最前面（成為目前使用中的帳號）
    suspend fun login(username: String, password: String): LoginResult

    // 切換使用中的帳號：把 userId 對應的帳號移到清單最前面；找不到就什麼都不做
    suspend fun switchAccount(userId: Long)

    // 登出目前使用中的帳號：作廢 server 端 refresh token 並從本機移除；失敗也會移除
    suspend fun logout()

    // 使用中帳號的登入過期提示（refresh 被 server 拒絕而移除時設定）；只存在記憶體，沒有待顯示的提示時是 null
    val expiredLogin: StateFlow<ExpiredLogin?>

    // 清掉提示：只有目前的提示是這個 userId 才清，其他情況什麼都不做
    fun dismissExpiredLogin(userId: Long)
}
