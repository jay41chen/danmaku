package io.github.jay41chen.danmaku.ui.navigation

import androidx.navigation3.runtime.NavKey
import io.github.jay41chen.danmaku.ui.session.SessionState
import kotlinx.serialization.Serializable

@Serializable
sealed interface AppKey : NavKey {
    @Serializable
    data object Login : AppKey

    @Serializable
    data object Home : AppKey

    @Serializable
    data class Room(val publicId: String) : AppKey
}

// stack 是否在登出區（只有登入頁）；不是的話就是登入區（Home 開頭、使用者點出來的那一疊）
private val List<AppKey>.inLoggedOutArea: Boolean
    get() = AppKey.Login in this

// session 改變（或畫面重建）時呼叫：檢查 stack 所在的區域和登入狀態是否一致。
// 回傳 null = 不用動；非 null = 把整個 stack 換成這個。
internal fun reconcile(stack: List<AppKey>, session: SessionState): List<AppKey>? =
    when (session) {
        SessionState.Loading -> null                                    // 還不知道登入狀態，先不動
        SessionState.LoggedOut ->
            if (stack.inLoggedOutArea) null else listOf(AppKey.Login)   // 在登入區 → 整區換成登入頁
        SessionState.LoggedIn ->
            if (stack.inLoggedOutArea) listOf(AppKey.Home) else null    // 剛登入成功 → 換到 Home
    }
