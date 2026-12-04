package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.RoomDetail

sealed interface RoomUiState {
    data object Loading : RoomUiState
    data class Loaded(val detail: RoomDetail) : RoomUiState
    data object NotFound : RoomUiState
    data object Error : RoomUiState
}
