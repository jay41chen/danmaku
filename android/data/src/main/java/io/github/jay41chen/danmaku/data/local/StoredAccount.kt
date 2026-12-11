package io.github.jay41chen.danmaku.data.local

import io.github.jay41chen.danmaku.domain.model.User

// 本機存的一個帳號：身分 + 這個帳號的 token；清單裡的順序 = 最近使用的在前，第一個就是目前使用中的帳號
internal class StoredAccount(
    val user: User,
    val token: AuthToken,
)
