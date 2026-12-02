package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import io.github.jay41chen.danmaku.ui.home.Home
import io.github.jay41chen.danmaku.ui.home.homeScreen

@Composable
fun DanmakuNavHost(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    NavHost(navController = navController, startDestination = Home, modifier = modifier) {
        homeScreen()
    }
}
