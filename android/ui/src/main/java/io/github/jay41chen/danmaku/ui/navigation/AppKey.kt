package io.github.jay41chen.danmaku.ui.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface AppKey : NavKey {
    // 登入頁：訪客主動開的一般頁面；redirectTo = 登入成功後要接著去的頁面（null = 回到原頁）
    @Serializable
    data class Login(val redirectTo: AppKey? = null) : AppKey

    @Serializable
    data object Home : AppKey

    @Serializable
    data class Room(val publicId: String) : AppKey

    // 需要登入的頁面：建立房間頁（清單見 NavReducer 的 requiresLogin）
    @Serializable
    data object CreateRoom : AppKey
}
