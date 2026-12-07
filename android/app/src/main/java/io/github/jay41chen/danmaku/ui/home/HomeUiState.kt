package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.domain.model.User

sealed interface HomeUiState {
    // 訪客，沒有 token，不打 /me
    data object Guest : HomeUiState
    data object Loading : HomeUiState
    data class Loaded(val user: User) : HomeUiState
    data object Error : HomeUiState
}
