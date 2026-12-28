package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import io.github.jay41chen.danmaku.ui.R
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme
import kotlinx.coroutines.flow.flowOf

@Composable
internal fun RoomList(
    rooms: LazyPagingItems<Room>,
    onRoomClick: (publicId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    when (rooms.loadState.refresh) {
        is LoadState.Error -> {
            RoomListError(modifier = modifier, onRetry = { rooms.retry() })
        }

        LoadState.Loading -> {
            RoomListLoading(modifier = modifier)
        }

        is LoadState.NotLoading -> {
            if (rooms.itemCount == 0) {
                RoomListEmpty(modifier = modifier)
            } else {
                LazyColumn(
                    modifier = modifier,
                ) {
                    items(count = rooms.itemCount, key = rooms.itemKey { it.publicId }) { index ->
                        val room = rooms[index]
                        if (room != null) RoomItem(room = room, onClick = { onRoomClick(room.publicId) }) else RoomItemPlaceholder()
                    }
                    item {
                        RoomListFooter(state = rooms.loadState.append, onRetry = { rooms.retry() })
                    }
                }
            }
        }
    }

}

// 列表載入中：在給定的範圍內置中顯示 spinner（refresh 時佔滿整塊，append 時由呼叫端給一行的大小）
@Composable
private fun RoomListLoading(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

// 載完但沒有任何房間
@Composable
private fun RoomListEmpty(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.rooms_empty))
    }
}

// 列表最後一行：下一頁（append）載入中顯示 spinner、失敗顯示重試；沒在載入就不畫
@Composable
private fun RoomListFooter(
    state: LoadState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowModifier = modifier
        .fillMaxWidth()
        .padding(16.dp)
    when (state) {
        is LoadState.Loading -> RoomListLoading(modifier = rowModifier)
        is LoadState.Error -> RoomListError(modifier = rowModifier, onRetry = onRetry)
        is LoadState.NotLoading -> Unit
    }
}

@Composable
private fun RoomItem(room: Room, onClick: () -> Unit, modifier: Modifier = Modifier) {
    // 整列可點
    ListItem(
        headlineContent = { Text(room.name) },
        modifier = modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun RoomItemPlaceholder(modifier: Modifier = Modifier) {
    ListItem(
        headlineContent = {
            Box(
                Modifier
                    .fillMaxWidth(0.4f)
                    .height(16.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )
        },
        modifier = modifier,
    )
}

@Composable
private fun RoomListError(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.rooms_error))
        Button(onClick = onRetry) { Text(stringResource(R.string.home_retry)) }
    }
}

// 空狀態：refresh 已載完（NotLoading）且 0 筆 → 應顯示「目前沒有房間」
@Preview(showBackground = true)
@Composable
private fun RoomListEmptyPreview() {
    val empty = PagingData.empty<Room>(
        sourceLoadStates = LoadStates(
            refresh = LoadState.NotLoading(endOfPaginationReached = true),
            prepend = LoadState.NotLoading(endOfPaginationReached = true),
            append = LoadState.NotLoading(endOfPaginationReached = true),
        ),
    )
    DanmakuTheme {
        RoomList(rooms = flowOf(empty).collectAsLazyPagingItems(), onRoomClick = {}, modifier = Modifier.fillMaxSize())
    }
}
