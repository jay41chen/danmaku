package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme
import java.time.Instant
// 房間詳細頁：publicId 由導航傳入，用 assisted factory 建 ViewModel
@Composable
fun RoomRoute(
    publicId: String,
    onBack: () -> Unit,
    onLoginClick: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RoomViewModel = hiltViewModel<RoomViewModel, RoomViewModel.Factory>(
        creationCallback = { it.create(publicId) },
    ),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RoomScreen(
        state = state,
        onBack = onBack,
        onReload = { viewModel.reload() },
        onInputChange = viewModel::onInputChange,
        onSend = { viewModel.send() },
        onResend = viewModel::resend,
        onDiscard = viewModel::discard,
        onLoginClick = onLoginClick,
        onLoadOlder = { viewModel.loadOlder() },
        onReturnToNewest = { viewModel.returnToNewest() },
        onLaunched = viewModel::onLaunched,
        nowMillis = viewModel::nowMillis,
        modifier = modifier,
    )
}

// 無狀態的畫面：依 state 顯示載入中、房間（房主、訊息列表、輸入區）、不存在、錯誤（可重新載入）
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(
    state: RoomUiState,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onResend: (String) -> Unit,
    onDiscard: (String) -> Unit,
    onLoginClick: () -> Unit,
    onLoadOlder: () -> Unit,
    onReturnToNewest: () -> Unit,
    onLaunched: (Long) -> Unit,
    nowMillis: () -> Long,
    modifier: Modifier = Modifier,
) {
    val content = state.content
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    if (content is RoomContent.Loaded) Text(content.detail.room.name)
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
        if (content is RoomContent.Loaded) {
            // 彈幕帶最多佔內容區 30%，橫向時訊息列表才有空間；
            // 用 BoxWithConstraints 量 inset 與 padding 之後的實際高度（不用 WindowSizeClass：要新增 material3-adaptive 依賴）
            // 軌道數只看視窗（直向／橫向），在 imePadding 之前量：開關鍵盤不改軌道數，打字送出時軌道不會變少
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                // 軌道高度跟著字體縮放：量一行代表字串（含上伸、下伸的字）的高度，再加自己的框的上下框線；
                // 預設字體下仍是 DANMAKU_LANE_HEIGHT_DP。大字體時軌道變高、軌道數會變少，字和框才不會被切掉
                val textMeasurer = rememberTextMeasurer()
                val textStyle = danmakuTextStyle()
                val density = LocalDensity.current
                val laneHeight = remember(textStyle, density) {
                    val textHeightPx = textMeasurer.measure("國Ag", textStyle, maxLines = 1, softWrap = false).size.height
                    danmakuLaneHeight(
                        textHeight = with(density) { textHeightPx.toDp() },
                        verticalExtra = SelfBorderWidth * 2,
                        min = DANMAKU_LANE_HEIGHT_DP.dp,
                    )
                }
                val laneCount = danmakuLaneCount(maxHeight, laneHeight)
                // imePadding 放在 Column：鍵盤開啟時輸入框仍在鍵盤上方、列表縮小，但不影響上面量的 maxHeight
                Column(modifier = Modifier.fillMaxSize().imePadding()) {
                    Text(
                        text = stringResource(R.string.room_owner, content.detail.ownerUsername),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    DanmakuBand(
                        launchQueue = state.launchQueue,
                        hiddenUserIds = state.danmakuHiddenUserIds,
                        selfId = state.selfId,
                        laneCount = laneCount,
                        laneHeight = laneHeight,
                        onLaunched = onLaunched,
                        nowMillis = nowMillis,
                    )
                    MessageList(
                        messages = content.messages,
                        pendingSends = state.visiblePendingSends,
                        onResend = onResend,
                        onDiscard = onDiscard,
                        canLoadOlder = content.canLoadOlder,
                        olderLoadStatus = content.olderLoadStatus,
                        onLoadOlder = onLoadOlder,
                        onReturnToNewest = onReturnToNewest,
                        modifier = Modifier.weight(1f),
                    )
                    Composer(
                        input = state.input,
                        availability = state.availability,
                        sendEnabled = state.sendEnabled,
                        onInputChange = onInputChange,
                        onSend = onSend,
                        onLoginClick = onLoginClick,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (content) {
                    RoomContent.Loading -> CircularProgressIndicator()
                    RoomContent.NotFound -> Text(stringResource(R.string.room_not_found))
                    RoomContent.Error -> {
                        Text(
                            text = stringResource(R.string.room_error),
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(onClick = onReload) { Text(stringResource(R.string.home_retry)) }
                    }

                    is RoomContent.Loaded -> Unit
                }
            }
        }
    }
}

private val previewDetail = RoomDetail(
    room = Room("a1", "聊天室"),
    ownerUsername = "Jay",
    createdAt = Instant.parse("2026-12-04T01:02:03Z"),
)

private val previewMessages = listOf(
    Message(1, 1, "Jay", "大家好"),
    Message(2, null, null, "匿名留言"),
    Message(3, 2, "Amy", "哈囉"),
)

@Preview(showBackground = true)
@Composable
private fun RoomScreenLoadingPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(content = RoomContent.Loading),
            onBack = {}, onReload = {}, onInputChange = {}, onSend = {}, onResend = {}, onDiscard = {}, onLoginClick = {}, onLoadOlder = {}, onReturnToNewest = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenLoadedPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(
                content = RoomContent.Loaded(previewDetail, previewMessages),
                input = "hi",
                availability = SendAvailability.Allowed,
            ),
            onBack = {}, onReload = {}, onInputChange = {}, onSend = {}, onResend = {}, onDiscard = {}, onLoginClick = {}, onLoadOlder = {}, onReturnToNewest = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenGuestPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(
                content = RoomContent.Loaded(previewDetail, previewMessages),
                availability = SendAvailability.LoginRequired,
            ),
            onBack = {}, onReload = {}, onInputChange = {}, onSend = {}, onResend = {}, onDiscard = {}, onLoginClick = {}, onLoadOlder = {}, onReturnToNewest = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenNotFoundPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(content = RoomContent.NotFound),
            onBack = {}, onReload = {}, onInputChange = {}, onSend = {}, onResend = {}, onDiscard = {}, onLoginClick = {}, onLoadOlder = {}, onReturnToNewest = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenErrorPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(content = RoomContent.Error),
            onBack = {}, onReload = {}, onInputChange = {}, onSend = {}, onResend = {}, onDiscard = {}, onLoginClick = {}, onLoadOlder = {}, onReturnToNewest = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}
