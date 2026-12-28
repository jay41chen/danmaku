package io.github.jay41chen.danmaku.ui.home

import io.github.jay41chen.danmaku.domain.model.User

sealed interface HomeUiState {
    // 訪客，本機沒有任何帳號
    data object Guest : HomeUiState
    data object Loading : HomeUiState
    // user = 使用中的帳號；accounts = 本機所有帳號（含 user）
    data class Loaded(val user: User, val accounts: List<User>) : HomeUiState
}
