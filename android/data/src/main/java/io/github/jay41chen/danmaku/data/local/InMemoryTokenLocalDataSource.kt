package io.github.jay41chen.danmaku.data.local

import javax.inject.Inject

internal class InMemoryTokenLocalDataSource @Inject constructor() : TokenLocalDataSource {
    private var token: AuthToken? = null
    override suspend fun save(token: AuthToken) {
        this.token = token
    }

    override suspend fun get(): AuthToken? {
        return this.token
    }

    override suspend fun clear() {
        this.token = null
    }

}