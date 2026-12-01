package io.github.jay41chen.danmaku.data.local

import kotlinx.coroutines.flow.Flow

internal interface TokenLocalDataSource {
    // 目前的 token；登入、refresh、登出時會發出新值，沒登入是 null（1f-4 用它決定顯示 Login 或 Home）
    val token: Flow<AuthToken?>

    suspend fun save(token: AuthToken)
    suspend fun get(): AuthToken?
    suspend fun clear()
}
