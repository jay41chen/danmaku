package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.domain.model.PopularRoom

// 熱門區塊的狀態：還沒成功載入過（載入中或首次就失敗）→ Hidden，整區不顯示；成功過就是 Loaded，之後失敗保留上一份（同 web 的 usePopularRooms）
sealed interface PopularRoomsUiState {
    data object Hidden : PopularRoomsUiState
    data class Loaded(val rooms: List<PopularRoom>) : PopularRoomsUiState
}
