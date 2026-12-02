package io.github.jay41chen.danmaku.ui.session

// app 最外層的登入狀態：只看本機有沒有 token（Q806），不打 API
sealed interface SessionState {
    data object Loading : SessionState   // 還沒讀到 DataStore 的第一個值
    data object LoggedOut : SessionState
    data object LoggedIn : SessionState
}
