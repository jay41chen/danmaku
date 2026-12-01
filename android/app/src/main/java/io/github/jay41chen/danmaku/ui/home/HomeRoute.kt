package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

@Composable
fun HomeRoute(
    username: String,
    modifier: Modifier = Modifier,
) {
    HomeScreen(username = username, modifier = modifier)
}

@Composable
fun HomeScreen(
//    state: HomeUIState,
    username: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("Hi ${username}")
    }
}