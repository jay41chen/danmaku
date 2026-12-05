package io.github.jay41chen.danmaku.ui.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface AppKey : NavKey {
    @Serializable
    data object Login : AppKey

    @Serializable
    data object Home : AppKey

    @Serializable
    data class Room(val publicId: String) : AppKey

    // 登入區：建立房間頁
    @Serializable
    data object CreateRoom : AppKey
}
