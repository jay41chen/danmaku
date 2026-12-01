package io.github.jay41chen.danmaku.data.local

class InMemoryTokenLocalDataSource : TokenLocalDataSource {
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