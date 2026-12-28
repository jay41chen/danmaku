package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.ui.R
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import kotlinx.coroutines.launch

// LazyColumn 裡「抓更舊一頁」狀態列的 key；和訊息（Long）、待送紀錄（UUID 字串）不會撞
private const val OLDER_LOAD_ROW_KEY = "older-load-row"

// 訊息列表：messages 是舊的在前，reverseLayout 從底部往上排，所以要反過來給，最新的才會在最底下（item 0）；
// 待送的列排在所有訊息之後（最底下，最新的待送在最下面）；抓更舊一頁的狀態列在最頂端。
// 什麼時候自動捲到最新、什麼時候要更舊的一頁：見 MessageListScroll.kt
@Composable
internal fun MessageList(
    messages: List<Message>,
    pendingSends: List<PendingSend>,
    onResend: (String) -> Unit,
    onDiscard: (String) -> Unit,
    canLoadOlder: Boolean,
    olderLoadStatus: OlderLoadStatus,
    onLoadOlder: () -> Unit,
    onReturnToNewest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val shouldAutoScroll = rememberShouldAutoScroll(listState)

    MessageListScrollEffects(
        listState = listState,
        shouldAutoScroll = shouldAutoScroll,
        newestMessageId = messages.lastOrNull()?.id,
        pendingSendCount = pendingSends.size,
        canLoadOlder = canLoadOlder,
        olderLoadStatus = olderLoadStatus,
        onLoadOlder = onLoadOlder,
    )

    // 離開過又回來才通知一次；rememberSaveable：轉螢幕後仍記得自己離開過
    var leftNewest by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(shouldAutoScroll) {
        if (!shouldAutoScroll) {
            leftNewest = true
        } else if (leftNewest) {
            leftNewest = false
            onReturnToNewest()
        }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, alignment = Alignment.Bottom),
        ) {
            // reverseLayout：前面的 item 在比較下面，所以待送的（最新的）先給；key 一個是 Long、一個是 String，不會撞
            items(pendingSends.asReversed(), key = { it.key }) { pending ->
                PendingRow(pending, onResend = { onResend(pending.key) }, onDiscard = { onDiscard(pending.key) })
            }
            items(messages.asReversed(), key = { it.id }) { message -> MessageRow(message) }
            if (shouldShowOlderLoadRow(olderLoadStatus, canLoadOlder)) {
                item(key = OLDER_LOAD_ROW_KEY) {
                    OlderLoadRow(olderLoadStatus, onLoadOlder = onLoadOlder)
                }
            }
        }
        if (!shouldAutoScroll) {
            ReturnToNewestButton(
                hasFailedSend = pendingSends.any { it.status is PendingSendStatus.Failed },
                // 用有動畫的捲動：看得出是往下捲回最新，不是畫面突然換掉
                onClick = { scope.launch { listState.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            )
        }
    }
}

// 最舊那端的狀態列：Loading 轉圈；Failed 顯示「載入失敗」和「重試」；Idle 沒有內容。
// Loading 和 Failed 一樣高：按「重試」後列高變矮的話，停在最舊端的列表會跟著位移
@Composable
private fun OlderLoadRow(
    olderLoadStatus: OlderLoadStatus,
    onLoadOlder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (olderLoadStatus == OlderLoadStatus.Idle) return
    val isLoading = olderLoadStatus == OlderLoadStatus.Loading
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Loading 時失敗內容照樣排版、只是藏起來：高度跟著字體大小走，不用猜固定的 dp。
        // alpha(0f) 只是看不到，所以還要清掉 semantics（TalkBack）並停用按鈕（點擊）
        Column(
            modifier = if (isLoading) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.room_older_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onLoadOlder, enabled = !isLoading) {
                Text(stringResource(R.string.home_retry))
            }
        }
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
        }
    }
}

// 不在最新一則附近時蓋在列表底部的按鈕；有送失敗的訊息時改用文字提醒（那一列在畫面外）
@Composable
private fun ReturnToNewestButton(
    hasFailedSend: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(onClick = onClick, modifier = modifier) {
        val label = if (hasFailedSend) R.string.room_return_to_newest_send_failed else R.string.room_return_to_newest
        Text(stringResource(label))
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

// 一筆待送紀錄：Sending 時變淡並顯示「傳送中…」；Failed 時顯示錯誤文字與「重送」「刪除」
@Composable
private fun PendingRow(
    pending: PendingSend,
    onResend: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (val status = pending.status) {
        PendingSendStatus.Sending -> Column(modifier = modifier.fillMaxWidth().alpha(0.5f)) {
            Text(text = pending.content, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(R.string.room_pending_sending),
                style = MaterialTheme.typography.labelSmall,
            )
        }

        is PendingSendStatus.Failed -> Column(modifier = modifier.fillMaxWidth()) {
            Text(text = pending.content, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = status.error.toMessage(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            Row {
                TextButton(onClick = onResend) { Text(stringResource(R.string.room_pending_resend)) }
                TextButton(onClick = onDiscard) { Text(stringResource(R.string.room_pending_discard)) }
            }
        }
    }
}
