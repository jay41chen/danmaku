package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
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
        onRetry = { viewModel.retry() },
        onInputChange = viewModel::onInputChange,
        onSend = { viewModel.send() },
        onLoginClick = onLoginClick,
        onLaunched = viewModel::onLaunched,
        nowMillis = viewModel::nowMillis,
        modifier = modifier,
    )
}

// 無狀態的畫面：依 state 顯示載入中、房間（房主、訊息列表、輸入區）、不存在、錯誤（可重試）
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(
    state: RoomUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onLoginClick: () -> Unit,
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
                val laneCount = danmakuLaneCount(maxHeight, DANMAKU_LANE_HEIGHT_DP.dp)
                // imePadding 放在 Column：鍵盤開啟時輸入框仍在鍵盤上方、列表縮小，但不影響上面量的 maxHeight
                Column(modifier = Modifier.fillMaxSize().imePadding()) {
                    Text(
                        text = stringResource(R.string.room_owner, content.detail.ownerUsername),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    if (USE_CANVAS_DANMAKU) {
                        DanmakuCanvasStage(
                            launchQueue = state.launchQueue,
                            hiddenUserIds = state.danmakuHiddenUserIds,
                            selfId = state.selfId,
                            laneCount = laneCount,
                            onLaunched = onLaunched,
                            nowMillis = nowMillis,
                        )
                    } else {
                        DanmakuStage(
                            launchQueue = state.launchQueue,
                            hiddenUserIds = state.danmakuHiddenUserIds,
                            selfId = state.selfId,
                            laneCount = laneCount,
                            onLaunched = onLaunched,
                            nowMillis = nowMillis,
                        )
                    }
                    MessageList(messages = content.messages, modifier = Modifier.weight(1f))
                    Composer(
                        input = state.input,
                        isSending = state.isSending,
                        sendError = state.sendError,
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
                        Button(onClick = onRetry) { Text(stringResource(R.string.home_retry)) }
                    }

                    is RoomContent.Loaded -> Unit
                }
            }
        }
    }
}

// 訊息列表：messages 是舊的在前，reverseLayout 從底部往上排，所以要反過來給，最新的才會在最底下；
// 最新一則的 id 變了（自己或別人發的）就捲回最底（item 0）
@Composable
private fun MessageList(messages: List<Message>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    val newestId = messages.lastOrNull()?.id
    LaunchedEffect(newestId) { listState.scrollToItem(0) }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        reverseLayout = true,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, alignment = Alignment.Bottom),
    ) {
        items(messages.asReversed(), key = { it.id }) { message -> MessageRow(message) }
    }
}

// 一則訊息：發送者與內容分成兩個 Text，避免 RTL 文字在欄位之間被重排
@Composable
private fun MessageRow(message: Message, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = message.username ?: stringResource(R.string.room_message_anonymous),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(text = message.content, style = MaterialTheme.typography.bodyLarge)
    }
}

// 輸入區：依 availability 顯示輸入框 + 送出鈕、「登入後發言」或停用的輸入框；錯誤顯示在下方
@Composable
private fun Composer(
    input: String,
    isSending: Boolean,
    sendError: SendMessageResult.Error?,
    availability: SendAvailability,
    sendEnabled: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onLoginClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        when (availability) {
            SendAvailability.LoginRequired -> {
                Button(onClick = onLoginClick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.room_login_to_send))
                }
            }

            SendAvailability.Allowed, SendAvailability.Unavailable -> {
                val allowed = availability == SendAvailability.Allowed
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = onInputChange,
                        modifier = Modifier.weight(1f),
                        enabled = allowed,
                        readOnly = isSending,
                        label = { Text(stringResource(R.string.room_input_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (sendEnabled) onSend()
                        }),
                    )
                    Button(onClick = onSend, enabled = sendEnabled) {
                        Text(stringResource(R.string.room_send))
                    }
                }
            }
        }
        sendError?.let { error ->
            Text(
                text = error.toMessage(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

// 把 domain 的發送失敗翻成給使用者看的文字；when 窮舉，新增 Error 時 compiler 會提醒
@Composable
private fun SendMessageResult.Error.toMessage(): String = when (this) {
    is SendMessageResult.InvalidContent -> when (code) {
        "content_empty" -> stringResource(R.string.room_send_error_empty)
        "content_too_long" -> stringResource(R.string.room_send_error_too_long)
        "content_invalid" -> stringResource(R.string.room_send_error_invalid)
        else -> stringResource(R.string.room_send_error_content_other)
    }

    is SendMessageResult.RateLimited -> stringResource(
        R.string.room_send_error_rate_limited,
        retryAfterSeconds
    )

    SendMessageResult.RoomNotFound -> stringResource(R.string.room_not_found)
    is SendMessageResult.Failure -> when (error) {
        ApiError.Unauthorized -> stringResource(R.string.room_send_error_unauthorized)
        ApiError.NetworkError -> stringResource(R.string.room_send_error_network)
        else -> stringResource(R.string.room_send_error_failure)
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
            onBack = {}, onRetry = {}, onInputChange = {}, onSend = {}, onLoginClick = {}, onLaunched = {}, nowMillis = { 0L },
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
            onBack = {}, onRetry = {}, onInputChange = {}, onSend = {}, onLoginClick = {}, onLaunched = {}, nowMillis = { 0L },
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
            onBack = {}, onRetry = {}, onInputChange = {}, onSend = {}, onLoginClick = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenNotFoundPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(content = RoomContent.NotFound),
            onBack = {}, onRetry = {}, onInputChange = {}, onSend = {}, onLoginClick = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun RoomScreenErrorPreview() {
    DanmakuTheme {
        RoomScreen(
            state = RoomUiState(content = RoomContent.Error),
            onBack = {}, onRetry = {}, onInputChange = {}, onSend = {}, onLoginClick = {}, onLaunched = {}, nowMillis = { 0L },
        )
    }
}
