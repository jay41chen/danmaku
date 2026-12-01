package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navOptions
import io.github.jay41chen.danmaku.ui.home.homeScreen
import io.github.jay41chen.danmaku.ui.home.navigateToHome
import io.github.jay41chen.danmaku.ui.login.Login
import io.github.jay41chen.danmaku.ui.login.loginScreen

@Composable
fun DanmakuNavHost(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    NavHost(navController = navController, startDestination = Login, modifier = modifier) {
        loginScreen(onLoggedIn = { username ->
            navController.navigateToHome(
                username,
                navOptions = navOptions {
                    popUpTo<Login> { inclusive = true }
                })
        })
        homeScreen()
    }
}