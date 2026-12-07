package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.paging.PagingData
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.User
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme
import kotlinx.coroutines.flow.flowOf

@Composable
fun HomeRoute(
    onRoomClick: (publicId: String) -> Unit,
    onCreateRoomClick: () -> Unit,
    onLoginClick: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val rooms = viewModel.rooms.collectAsLazyPagingItems()
    val popular by viewModel.popularRooms.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        rooms = rooms,
        popular = popular,
        onRetry = { viewModel.retry() },
        onLogout = { viewModel.logout() },
        onRoomClick = onRoomClick,
        onCreateRoomClick = onCreateRoomClick,
        onLoginClick = onLoginClick,
        modifier = modifier,
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    rooms: LazyPagingItems<Room>,
    popular: PopularRoomsUiState,
    onRetry: () -> Unit,
    onLogout: () -> Unit,
    onRoomClick: (publicId: String) -> Unit,
    onCreateRoomClick: () -> Unit,
    onLoginClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (state) {
            HomeUiState.Guest -> Button(onClick = onLoginClick) { Text(stringResource(R.string.home_login)) }
            HomeUiState.Loading -> CircularProgressIndicator()
            is HomeUiState.Loaded -> Text(
                stringResource(
                    R.string.home_greeting,
                    state.user.username
                )
            )

            HomeUiState.Error -> {
                Text(
                    text = stringResource(R.string.home_error),
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = onRetry) { Text(stringResource(R.string.home_retry)) }
            }
        }
        Button(onClick = onCreateRoomClick) { Text(stringResource(R.string.home_create_room)) }
        if (state != HomeUiState.Guest) {
            Button(onClick = onLogout) { Text(stringResource(R.string.home_logout)) }
        }
        PopularRooms(state = popular, onRoomClick = onRoomClick, modifier = Modifier.fillMaxWidth())
        RoomList(
            rooms, onRoomClick, Modifier
                .weight(1f)
                .fillMaxWidth()
        )
    }
}

@Composable
private fun previewRooms(): LazyPagingItems<Room> =
    flowOf(
        PagingData.from(
            listOf(
                Room("a1", "聊天室"),
                Room("b2", "遊戲台")
            )
        )
    ).collectAsLazyPagingItems()

@Preview(showBackground = true)
@Composable
private fun HomeScreenLoadingPreview() {
    DanmakuTheme {
        HomeScreen(
            state = HomeUiState.Loading,
            rooms = previewRooms(),
            popular = PopularRoomsUiState.Hidden,
            onRetry = {},
            onLogout = {},
            onRoomClick = {},
            onCreateRoomClick = {},
            onLoginClick = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenLoadedPreview() {
    DanmakuTheme {
        HomeScreen(
            state = HomeUiState.Loaded(User(1, "Jay")),
            rooms = previewRooms(),
            popular = PopularRoomsUiState.Hidden,
            onRetry = {},
            onLogout = {},
            onRoomClick = {},
            onCreateRoomClick = {},
            onLoginClick = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenErrorPreview() {
    DanmakuTheme {
        HomeScreen(
            state = HomeUiState.Error,
            rooms = previewRooms(),
            popular = PopularRoomsUiState.Hidden,
            onRetry = {},
            onLogout = {},
            onRoomClick = {},
            onCreateRoomClick = {},
            onLoginClick = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenGuestPreview() {
    DanmakuTheme {
        HomeScreen(
            state = HomeUiState.Guest,
            rooms = previewRooms(),
            popular = PopularRoomsUiState.Hidden,
            onRetry = {},
            onLogout = {},
            onRoomClick = {},
            onCreateRoomClick = {},
            onLoginClick = {})
    }
}
