package io.github.jay41chen.danmaku.data.remote.dto

import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class UserResponse(
    @SerialName("id")
    val id: Long,
    @SerialName("username")
    val username: String
)

// DTO → domain 的轉換放在 data 層，domain 不知道 DTO
internal fun UserResponse.toUser(): User = User(id = id, username = username)
