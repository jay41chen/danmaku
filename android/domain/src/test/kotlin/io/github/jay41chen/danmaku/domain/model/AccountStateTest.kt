package io.github.jay41chen.danmaku.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountStateTest {
    // 訪客沒有身分
    @Test
    fun userId_guest_isNull() {
        assertNull(AccountState.Guest.userId)
    }

    // 已登入 → 該 user 的 id
    @Test
    fun userId_loggedIn_isUserId() {
        assertEquals(7L, AccountState.LoggedIn(User(7, "Jay")).userId)
    }
}
