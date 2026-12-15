package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.Message

// 訊息列表：messages 是舊的在前，reverseLayout 從底部往上排，所以要反過來給，最新的才會在最底下；
// 最新一則的 id 變了（自己或別人發的）就捲回最底（item 0）
@Composable
internal fun MessageList(messages: List<Message>, modifier: Modifier = Modifier) {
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
