package io.github.jay41chen.danmaku.ui.home

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavOptions
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable

@Serializable
data class Home(val username: String)

fun NavController.navigateToHome(username: String, navOptions: NavOptions? = null) {
    navigate(Home(username), navOptions)
}

fun NavGraphBuilder.homeScreen() {
    composable<Home> { backStackEntry ->
        val home: Home = backStackEntry.toRoute()   // import androidx.navigation.toRoute
        HomeRoute(username = home.username)
    }
}