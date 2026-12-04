package io.github.jay41chen.danmaku.ui.navigation

import io.github.jay41chen.danmaku.ui.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReconcileTest {
    private val room = AppKey.Room("a")

    // 還不知道登入狀態：登入區的 stack 不動
    @Test
    fun `Loading keeps a logged-in stack`() {
        assertNull(reconcile(listOf(AppKey.Home, room), SessionState.Loading))
    }

    // 還不知道登入狀態：登入頁不動
    @Test
    fun `Loading keeps the login stack`() {
        assertNull(reconcile(listOf(AppKey.Login), SessionState.Loading))
    }

    // 已經在登入頁：旋轉後重跑不能重建登入頁
    @Test
    fun `LoggedOut keeps the login stack`() {
        assertNull(reconcile(listOf(AppKey.Login), SessionState.LoggedOut))
    }

    // 登出：Home 換成登入頁
    @Test
    fun `LoggedOut replaces Home with Login`() {
        assertEquals(listOf(AppKey.Login), reconcile(listOf(AppKey.Home), SessionState.LoggedOut))
    }

    // 登出：房間頁被丟掉
    @Test
    fun `LoggedOut drops Room and replaces with Login`() {
        assertEquals(
            listOf(AppKey.Login),
            reconcile(listOf(AppKey.Home, room), SessionState.LoggedOut),
        )
    }

    // 登入成功：登入頁換成 Home
    @Test
    fun `LoggedIn replaces Login with Home`() {
        assertEquals(listOf(AppKey.Home), reconcile(listOf(AppKey.Login), SessionState.LoggedIn))
    }

    // 已登入且在 Home：不動
    @Test
    fun `LoggedIn keeps Home`() {
        assertNull(reconcile(listOf(AppKey.Home), SessionState.LoggedIn))
    }

    // 已登入且在房間：保留使用者的位置
    @Test
    fun `LoggedIn keeps the user's position in Room`() {
        assertNull(reconcile(listOf(AppKey.Home, room), SessionState.LoggedIn))
    }

    // 冪等：套用一次之後再跑一次必須回傳 null
    @Test
    fun `reconcile is idempotent`() {
        val sessions = listOf(SessionState.LoggedOut, SessionState.LoggedIn)
        val stacks = listOf(listOf(AppKey.Home, room), listOf(AppKey.Login))
        for (session in sessions) {
            for (start in stacks) {
                val once = reconcile(start, session) ?: start
                assertNull("$session from $start", reconcile(once, session))
            }
        }
    }
}
