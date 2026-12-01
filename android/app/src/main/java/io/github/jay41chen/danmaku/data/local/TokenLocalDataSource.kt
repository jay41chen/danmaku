package io.github.jay41chen.danmaku.data.local

interface TokenLocalDataSource {
    suspend fun save(token: AuthToken)
    suspend fun get(): AuthToken?
    suspend fun clear()
}