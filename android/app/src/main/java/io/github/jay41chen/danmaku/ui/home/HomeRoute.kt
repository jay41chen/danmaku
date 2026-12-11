package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    onAddAccount: () -> Unit,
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
        onLogout = { viewModel.logout() },
        onSwitchAccount = { id -> viewModel.switchAccount(id) },
        onAddAccount = onAddAccount,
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
    onLogout: () -> Unit,
    onSwitchAccount: (userId: Long) -> Unit,
    onAddAccount: () -> Unit,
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
            is HomeUiState.Loaded -> AccountMenu(
                state = state,
                onSwitchAccount = onSwitchAccount,
                onAddAccount = onAddAccount,
                onLogout = onLogout,
            )
        }
        Button(onClick = onCreateRoomClick) { Text(stringResource(R.string.home_create_room)) }
        // Loaded 的登出在帳號選單裡；Loading 維持原本的登出按鈕
        if (state == HomeUiState.Loading) {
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

// 帳號選單：按鈕顯示目前使用者名稱，展開後列出所有帳號（目前的打勾）、新增帳號、登出目前帳號
@Composable
private fun AccountMenu(
    state: HomeUiState.Loaded,
    onSwitchAccount: (userId: Long) -> Unit,
    onAddAccount: () -> Unit,
    onLogout: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Button(onClick = { expanded = true }) {
            Text(state.user.username)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            state.accounts.forEach { account ->
                val isCurrent = account.id == state.user.id
                DropdownMenuItem(
                    text = { Text(account.username) },
                    trailingIcon = if (isCurrent) {
                        {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = stringResource(R.string.home_account_current),
                            )
                        }
                    } else null,
                    onClick = {
                        expanded = false
                        if (!isCurrent) onSwitchAccount(account.id)
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_add_account)) },
                onClick = {
                    expanded = false
                    onAddAccount()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_logout_current)) },
                onClick = {
                    expanded = false
                    onLogout()
                },
            )
        }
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
            onLogout = {},
            onSwitchAccount = {},
            onAddAccount = {},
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
            state = HomeUiState.Loaded(User(1, "Jay"), listOf(User(1, "Jay"), User(2, "Amy"))),
            rooms = previewRooms(),
            popular = PopularRoomsUiState.Hidden,
            onLogout = {},
            onSwitchAccount = {},
            onAddAccount = {},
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
            onLogout = {},
            onSwitchAccount = {},
            onAddAccount = {},
            onRoomClick = {},
            onCreateRoomClick = {},
            onLoginClick = {})
    }
}
