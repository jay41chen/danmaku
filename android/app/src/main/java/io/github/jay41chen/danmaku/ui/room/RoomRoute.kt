package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// 建立時間的顯示格式，依裝置時區
private val CREATED_AT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

// 房間詳細頁：publicId 由導航傳入，用 assisted factory 建 ViewModel
@Composable
fun RoomRoute(
    publicId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RoomViewModel = hiltViewModel<RoomViewModel, RoomViewModel.Factory>(
        creationCallback = { it.create(publicId) },
    ),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RoomScreen(
        state = state,
        onBack = onBack,
        onRetry = { viewModel.retry() },
        modifier = modifier,
    )
}

// 無狀態的畫面：依 state 顯示載入中、房間資訊、不存在、錯誤（可重試）
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(
    state: RoomUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    if (state is RoomUiState.Loaded) Text(state.detail.room.name)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.room_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (state) {
                RoomUiState.Loading -> CircularProgressIndicator()
                is RoomUiState.Loaded -> RoomInfo(detail = state.detail)
                RoomUiState.NotFound -> Text(stringResource(R.string.room_not_found))
                RoomUiState.Error -> {
                    Text(
                        text = stringResource(R.string.room_error),
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = onRetry) { Text(stringResource(R.string.home_retry)) }
                }
            }
        }
    }
}

// 房間資訊：名稱、房主、建立時間（用裝置時區顯示）
@Composable
private fun RoomInfo(detail: RoomDetail, modifier: Modifier = Modifier) {
    val createdAt = CREATED_AT_FORMATTER.format(detail.createdAt.atZone(ZoneId.systemDefault()))
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(detail.room.name, style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.room_owner, detail.ownerUsername))
        Text(stringResource(R.string.room_created_at, createdAt))
    }
}

private val previewDetail = RoomDetail(
    room = Room("a1", "聊天室"),
    ownerUsername = "Jay",
    createdAt = Instant.parse("2026-12-04T01:02:03Z"),
)

@Preview(showBackground = true)
@Composable
private fun RoomScreenLoadingPreview() {
    DanmakuTheme { RoomScreen(state = RoomUiState.Loading, onBack = {}, onRetry = {}) }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenLoadedPreview() {
    DanmakuTheme { RoomScreen(state = RoomUiState.Loaded(previewDetail), onBack = {}, onRetry = {}) }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenNotFoundPreview() {
    DanmakuTheme { RoomScreen(state = RoomUiState.NotFound, onBack = {}, onRetry = {}) }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenErrorPreview() {
    DanmakuTheme { RoomScreen(state = RoomUiState.Error, onBack = {}, onRetry = {}) }
}
