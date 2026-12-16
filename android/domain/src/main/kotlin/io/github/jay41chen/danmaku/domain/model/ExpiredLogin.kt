package io.github.jay41chen.danmaku.domain.model

// 某個帳號的登入已過期（refresh token 被 server 拒絕、帳號已從本機移除）；UI 用它顯示一次性提示
data class ExpiredLogin(
    val userId: Long,
    val username: String,
)
