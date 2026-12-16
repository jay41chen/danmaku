package io.github.jay41chen.danmaku.domain.model

// 目前使用中帳號的狀態，由 UserRepository 從本機帳號清單推導（不打 /me）；所有畫面共用
sealed interface AccountState {
    // 本機沒有任何帳號
    data object Guest : AccountState

    // 本機有帳號，user 是清單第一個（目前使用中的）
    data class LoggedIn(val user: User) : AccountState
}

// 目前使用中帳號的 user id；Guest 沒有身分所以是 null
val AccountState.userId: Long?
    get() = when (this) {
        AccountState.Guest -> null
        is AccountState.LoggedIn -> user.id
    }
