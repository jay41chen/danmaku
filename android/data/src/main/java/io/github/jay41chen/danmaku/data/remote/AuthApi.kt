package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.data.remote.dto.LoginResponse
import io.github.jay41chen.danmaku.data.remote.dto.UserResponse
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

interface AuthApi {
    @POST("login")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @GET("me")
    suspend fun me(): UserResponse
}