package io.github.jay41chen.danmaku.domain.model

// 目前登入者的狀態，由 UserRepository 依登入狀態推導；所有畫面共用
sealed interface CurrentUser {
    // 沒 token，不打 /me
    data object Guest : CurrentUser

    // 有 token，/me 進行中
    data object Loading : CurrentUser

    // /me 成功
    data class Loaded(val user: User) : CurrentUser

    // /me 失敗，可 retry
    data class Failed(val error: ApiError) : CurrentUser
}
