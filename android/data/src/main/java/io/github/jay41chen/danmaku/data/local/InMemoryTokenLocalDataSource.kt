package io.github.jay41chen.danmaku.data.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import javax.inject.Inject

internal class InMemoryTokenLocalDataSource @Inject constructor() : TokenLocalDataSource {
    private val _token = MutableStateFlow<AuthToken?>(null)

    override val token: Flow<AuthToken?> = _token.asStateFlow()

    override suspend fun save(token: AuthToken) {
        _token.value = token
    }

    override suspend fun get(): AuthToken? {
        return token.firstOrNull()
    }

    override suspend fun clear() {
        _token.value = null
    }
}
