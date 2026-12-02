package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.domain.model.User

// Home 的 username 區塊狀態：/me 載入中、成功、失敗（失敗顯示重試）
sealed interface HomeUiState {
    data object Loading : HomeUiState
    data class Loaded(val user: User) : HomeUiState
    data object Error : HomeUiState
}
