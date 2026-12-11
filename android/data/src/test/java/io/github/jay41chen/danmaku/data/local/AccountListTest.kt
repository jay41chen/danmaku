package io.github.jay41chen.danmaku.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

// 帳號清單的純函式：第一個 = 目前使用中；用 summary() 比對 "id:accessToken"
class AccountListTest {

    private val a = account(1)
    private val b = account(2)
    private val c = account(3)

    // ---- addOrMoveToFront ----

    @Test
    fun addOrMoveToFront_emptyList_returnsOnlyNewAccount() {
        assertEquals(listOf("1:a1"), addOrMoveToFront(emptyList(), a).summary())
    }

    @Test
    fun addOrMoveToFront_newUser_goesFirst() {
        assertEquals(listOf("1:a1", "2:a2"), addOrMoveToFront(listOf(b), a).summary())
    }

    @Test
    fun addOrMoveToFront_sameUserAlreadyFirst_replacedByNewOne() {
        val aNew = account(1, access = "a1-new")
        assertEquals(listOf("1:a1-new", "2:a2"), addOrMoveToFront(listOf(a, b), aNew).summary())
    }

    @Test
    fun addOrMoveToFront_sameUserNotFirst_movedToFrontWithNewToken() {
        val aNew = account(1, access = "a1-new")
        assertEquals(listOf("1:a1-new", "2:a2"), addOrMoveToFront(listOf(b, a), aNew).summary())
    }

    // ---- moveToFront ----

    @Test
    fun moveToFront_lastAccount_goesFirstOthersKeepOrder() {
        assertEquals(listOf("3:a3", "1:a1", "2:a2"), moveToFront(listOf(a, b, c), 3).summary())
    }

    @Test
    fun moveToFront_alreadyFirst_unchanged() {
        assertEquals(listOf("1:a1", "2:a2", "3:a3"), moveToFront(listOf(a, b, c), 1).summary())
    }

    @Test
    fun moveToFront_unknownId_unchanged() {
        assertEquals(listOf("1:a1", "2:a2", "3:a3"), moveToFront(listOf(a, b, c), 99).summary())
    }

    // ---- removeAccount ----

    @Test
    fun removeAccount_first_leavesOthers() {
        assertEquals(listOf("2:a2"), removeAccount(listOf(a, b), 1).summary())
    }

    @Test
    fun removeAccount_notFirst_keepsFirst() {
        assertEquals(listOf("1:a1"), removeAccount(listOf(a, b), 2).summary())
    }

    @Test
    fun removeAccount_unknownId_unchanged() {
        assertEquals(listOf("1:a1", "2:a2"), removeAccount(listOf(a, b), 99).summary())
    }

    @Test
    fun removeAccount_onlyAccount_returnsEmpty() {
        assertEquals(emptyList<String>(), removeAccount(listOf(a), 1).summary())
    }

    // ---- replaceToken ----

    @Test
    fun replaceToken_notFirst_changesOnlyThatTokenKeepsOrderAndUser() {
        val newToken = AuthToken("b2-new", "r2-new", 5L)
        val result = replaceToken(listOf(a, b), 2, newToken)
        assertEquals(listOf("1:a1", "2:b2-new"), result.summary())
        assertEquals("user2", result[1].user.username)
        assertEquals("r2-new", result[1].token.refreshToken)
    }

    @Test
    fun replaceToken_unknownId_unchanged_doesNotAddAccount() {
        val result = replaceToken(listOf(a, b), 99, AuthToken("x", "y", 0L))
        assertEquals(listOf("1:a1", "2:a2"), result.summary())
    }
}
