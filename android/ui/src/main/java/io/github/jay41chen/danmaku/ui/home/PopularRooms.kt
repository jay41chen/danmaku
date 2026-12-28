package io.github.jay41chen.danmaku.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.ui.R
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

@Composable
internal fun PopularRooms(
    state: PopularRoomsUiState,
    onRoomClick: (publicId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        PopularRoomsUiState.Hidden -> Unit // 不呼叫任何 composable 就不會畫
        is PopularRoomsUiState.Loaded -> Column(modifier = modifier) {
            Text(
                stringResource(R.string.popular_title),
                style = MaterialTheme.typography.titleSmall,
            )
            if (state.rooms.isEmpty()) {
                Text(stringResource(R.string.popular_empty))
            } else {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.rooms, key = { it.room.publicId }) { popular ->
                        SuggestionChip(
                            onClick = { onRoomClick(popular.room.publicId) },
                            label = {
                                Text(
                                    stringResource(
                                        R.string.popular_room_item,
                                        popular.room.name,
                                        popular.viewerCount,
                                    )
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun PopularRoomsLoadedPreview() {
    DanmakuTheme {
        PopularRooms(
            state = PopularRoomsUiState.Loaded(
                listOf(
                    PopularRoom(Room("a1", "聊天室"), 12),
                    PopularRoom(Room("b2", "遊戲台"), 3),
                )
            ),
            onRoomClick = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PopularRoomsEmptyPreview() {
    DanmakuTheme {
        PopularRooms(state = PopularRoomsUiState.Loaded(emptyList()), onRoomClick = {})
    }
}
