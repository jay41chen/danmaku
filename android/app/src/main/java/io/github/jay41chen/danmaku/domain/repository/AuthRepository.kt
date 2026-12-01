package io.github.jay41chen.danmaku.domain.repository

import io.github.jay41chen.danmaku.domain.model.LoginResult

interface AuthRepository {
    suspend fun login(username: String,password: String): LoginResult
}