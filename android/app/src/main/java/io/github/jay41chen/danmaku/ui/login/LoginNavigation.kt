package io.github.jay41chen.danmaku.ui.login

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable


@Serializable
object Login

// 把 Login 註冊進 NavHost；登入成功後要去哪，由呼叫端決定
fun NavGraphBuilder.loginScreen(onLoggedIn: (username: String) -> Unit) {
    composable<Login> { LoginRoute(onLoggedIn = onLoggedIn) }
}
