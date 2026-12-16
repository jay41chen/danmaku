package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus

// 訊息列表：messages 是舊的在前，reverseLayout 從底部往上排，所以要反過來給，最新的才會在最底下；
// 待送的列排在所有訊息之後（最底下，最新的待送在最下面）；
// 最新一則的 id 變了（自己或別人發的）、或待送列的數量變了就捲回最底（item 0）
@Composable
internal fun MessageList(
    messages: List<Message>,
    pendingSends: List<PendingSend>,
    onResend: (String) -> Unit,
    onDiscard: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val newestId = messages.lastOrNull()?.id
    LaunchedEffect(newestId, pendingSends.size) { listState.scrollToItem(0) }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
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
