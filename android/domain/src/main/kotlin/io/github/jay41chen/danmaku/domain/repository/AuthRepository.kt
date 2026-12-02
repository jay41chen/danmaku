package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User

interface AuthRepository {
    suspend fun login(username: String, password: String): LoginResult
    // 取回目前登入的 user（身分由 Authorization header 的 access token 決定）；沒 token 也照樣打，由 server 回 401
    suspend fun me(): ApiResult<User>
    // 登出：作廢 server 端 refresh token 並清掉本機 token；失敗也會清
    suspend fun logout()
}