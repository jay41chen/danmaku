package io.github.jay41chen.danmaku.ui.session

// app 最外層的登入狀態：由 AccountState（本機有沒有帳號，不打 API）加上 Loading 組成
sealed interface SessionState {
    data object Loading : SessionState   // 還沒讀到 DataStore 的第一個值
    data object Guest : SessionState
    data object LoggedIn : SessionState
}
