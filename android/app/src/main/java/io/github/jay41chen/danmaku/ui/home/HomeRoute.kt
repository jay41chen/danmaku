package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

@Composable
fun HomeRoute(
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        onRetry = { viewModel.retry() },
        onLogout = { viewModel.logout() },
        modifier = modifier,
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    onRetry: () -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (state) {
            HomeUiState.Loading -> CircularProgressIndicator()
            is HomeUiState.Loaded -> Text(stringResource(R.string.home_greeting, state.user.username))
            HomeUiState.Error -> {
                Text(
                    text = stringResource(R.string.home_error),
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = onRetry) { Text(stringResource(R.string.home_retry)) }
            }
        }
        Button(onClick = onLogout) { Text(stringResource(R.string.home_logout)) }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenLoadingPreview() {
    DanmakuTheme { HomeScreen(state = HomeUiState.Loading, onRetry = {}, onLogout = {}) }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenLoadedPreview() {
    DanmakuTheme {
        HomeScreen(state = HomeUiState.Loaded(User(1, "Jay")), onRetry = {}, onLogout = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenErrorPreview() {
    DanmakuTheme { HomeScreen(state = HomeUiState.Error, onRetry = {}, onLogout = {}) }
}
