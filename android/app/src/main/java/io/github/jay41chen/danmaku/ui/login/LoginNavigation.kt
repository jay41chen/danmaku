package io.github.jay41chen.danmaku.ui.login

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavOptions
import androidx.navigation.compose.composable
import androidx.navigation.navigation
import kotlinx.serialization.Serializable

// 登入流程的 nested graph（官方建議登入流程包成 nested graph）；外面只 navigate 到 AuthGraph，看不到裡面有哪些畫面
@Serializable
object AuthGraph

@Serializable
object Login

// 跳到登入流程
fun NavController.navigateToAuth(navOptions: NavOptions? = null) = navigate(AuthGraph, navOptions)

// 把登入流程登記進 NavHost
fun NavGraphBuilder.authGraph() {
    navigation<AuthGraph>(startDestination = Login) {
        composable<Login> { LoginRoute() }
    }
}
