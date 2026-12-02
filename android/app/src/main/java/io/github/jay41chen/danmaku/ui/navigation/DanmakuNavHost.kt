package io.github.jay41chen.danmaku.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navOptions
import io.github.jay41chen.danmaku.ui.home.Home
import io.github.jay41chen.danmaku.ui.home.homeScreen
import io.github.jay41chen.danmaku.ui.login.AuthGraph
import io.github.jay41chen.danmaku.ui.login.authGraph
import io.github.jay41chen.danmaku.ui.session.SessionState
import kotlin.reflect.KClass

@Composable
fun DanmakuNavHost(
    session: SessionState,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    // 冷啟動時候的入口
    val startDes = remember {
        return@remember session.destination()
    }
    // 同時也要觀察session的狀態
    LaunchedEffect(session) {
        val target = session.destination()
        if (navController.currentDestination.isRouteInHierarchy(target::class)) {
            return@LaunchedEffect
        }
        // 把所有的graph都退掉，再把目標target加進來
        navController.navigate(
            target,
            navOptions { popUpTo(navController.graph.id) { inclusive = true } })
    }
    NavHost(
        navController = navController, startDestination = startDes,
        modifier = modifier
    ) {
        homeScreen()
        authGraph()
    }

}

private fun NavDestination?.isRouteInHierarchy(route: KClass<*>): Boolean =
    this?.hierarchy?.any { it.hasRoute(route) } ?: false

private fun SessionState.destination(): Any = when (this) {
    SessionState.LoggedIn -> Home
    SessionState.LoggedOut, SessionState.Loading -> AuthGraph
}
