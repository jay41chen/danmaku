package io.github.jay41chen.danmaku.ui.navigation

import io.github.jay41chen.danmaku.ui.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReduceTest {
    private val roomA = AppKey.Room("a")
    private val roomB = AppKey.Room("b")

    // 還不知道登入狀態：登入區的 stack 不動
    @Test
    fun `Loading keeps a logged-in stack`() {
        assertNull(
            reduce(
                listOf(AppKey.Home, roomA),
                NavEvent.SessionChanged(SessionState.Loading)
            )
        )
    }

    // 還不知道登入狀態：登入頁不動
    @Test
    fun `Loading keeps the login stack`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.SessionChanged(SessionState.Loading)))
    }

    // 已經在登入頁：旋轉後重跑不能重建登入頁
    @Test
    fun `LoggedOut keeps the login stack`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.SessionChanged(SessionState.LoggedOut)))
    }

    // 登出：Home 換成登入頁
    @Test
    fun `LoggedOut replaces Home with Login`() {
        assertEquals(
            listOf(AppKey.Login),
            reduce(listOf(AppKey.Home), NavEvent.SessionChanged(SessionState.LoggedOut))
        )
    }

    // 登出：房間頁被丟掉
    @Test
    fun `LoggedOut drops Room and replaces with Login`() {
        assertEquals(
            listOf(AppKey.Login),
            reduce(listOf(AppKey.Home, roomA), NavEvent.SessionChanged(SessionState.LoggedOut)),
        )
    }

    // 登入成功：登入頁換成 Home
    @Test
    fun `LoggedIn replaces Login with Home`() {
        assertEquals(
            listOf(AppKey.Home),
            reduce(listOf(AppKey.Login), NavEvent.SessionChanged(SessionState.LoggedIn))
        )
    }

    // 已登入且在 Home：不動
    @Test
    fun `LoggedIn keeps Home`() {
        assertNull(reduce(listOf(AppKey.Home), NavEvent.SessionChanged(SessionState.LoggedIn)))
    }

    // 已登入且在房間：保留使用者的位置
    @Test
    fun `LoggedIn keeps the user's position in Room`() {
        assertNull(
            reduce(
                listOf(AppKey.Home, roomA),
                NavEvent.SessionChanged(SessionState.LoggedIn)
            )
        )
    }

    // 冪等：套用一次之後再跑一次必須回傳 null
    @Test
    fun `SessionChanged is idempotent`() {
        val sessions = listOf(SessionState.LoggedOut, SessionState.LoggedIn)
        val stacks = listOf(listOf(AppKey.Home, roomA), listOf(AppKey.Login))
        for (session in sessions) {
            for (start in stacks) {
                val once = reduce(start, NavEvent.SessionChanged(session)) ?: start
                assertNull("$session from $start", reduce(once, NavEvent.SessionChanged(session)))
            }
        }
    }

    // 正常進房
    @Test
    fun `OpenRoom from Home pushes Room`() {
        assertEquals(
            listOf(AppKey.Home, roomA),
            reduce(listOf(AppKey.Home), NavEvent.OpenRoom("a")),
        )
    }

    // 頂端不是 Home（連點同一間）
    @Test
    fun `OpenRoom is ignored when already in the same Room`() {
        assertNull(reduce(listOf(AppKey.Home, roomA), NavEvent.OpenRoom("a")))
    }

    // 頂端不是 Home（轉場中點了另一間）
    @Test
    fun `OpenRoom is ignored when another Room is on top`() {
        assertNull(reduce(listOf(AppKey.Home, roomA), NavEvent.OpenRoom(roomB.publicId)))
    }

    // 頂端不是 Home（登出區）
    @Test
    fun `OpenRoom is ignored in the logged-out area`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.OpenRoom("a")))
    }

    // 正常返回
    @Test
    fun `Back pops Room`() {
        assertEquals(listOf(AppKey.Home), reduce(listOf(AppKey.Home, roomA), NavEvent.Back))
    }

    // 只剩一頁（連點 ← 的第二下）
    @Test
    fun `Back keeps the last page Home`() {
        assertNull(reduce(listOf(AppKey.Home), NavEvent.Back))
    }

    // 只剩一頁
    @Test
    fun `Back keeps the last page Login`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.Back))
    }

    // OpenCreateRoom / RoomCreated 的規格（使用者實作 openCreateRoom、roomCreated，測試照這張表）：
    //   事件                    目前的 stack            → 結果
    //   OpenCreateRoom          [Home]                  [Home, CreateRoom]
    //   OpenCreateRoom          [Home, CreateRoom]      null
    //   OpenCreateRoom          [Home, Room("a")]       null
    //   OpenCreateRoom          [Login]                 null
    //   RoomCreated("x")        [Home, CreateRoom]      [Home, Room("x")]
    //   RoomCreated("x")        [Home]                  null
    //   RoomCreated("x")        [Home, Room("x")]       null（重建後重送）
    //   RoomCreated("x")        [Login]                 null

    // 正常開建立房間頁
    @Test
    fun `OpenCreateRoom from Home pushes CreateRoom`() {
        assertEquals(
            listOf(AppKey.Home, AppKey.CreateRoom),
            reduce(listOf(AppKey.Home), NavEvent.OpenCreateRoom),
        )
    }

    // 頂端不是 Home（連點「建立房間」）
    @Test
    fun `OpenCreateRoom is ignored when CreateRoom is already on top`() {
        assertNull(reduce(listOf(AppKey.Home, AppKey.CreateRoom), NavEvent.OpenCreateRoom))
    }

    // 頂端不是 Home（房間頁）
    @Test
    fun `OpenCreateRoom is ignored when Room is on top`() {
        assertNull(reduce(listOf(AppKey.Home, roomA), NavEvent.OpenCreateRoom))
    }

    // 頂端不是 Home（登出區）
    @Test
    fun `OpenCreateRoom is ignored in the logged-out area`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.OpenCreateRoom))
    }

    // 建立成功：建立頁換成新房間頁，返回會回 Home
    @Test
    fun `RoomCreated swaps the CreateRoom page for the Room page`() {
        assertEquals(
            listOf(AppKey.Home, AppKey.Room("x")),
            reduce(listOf(AppKey.Home, AppKey.CreateRoom), NavEvent.RoomCreated("x")),
        )
    }

    // 頂端不是 CreateRoom（Home）
    @Test
    fun `RoomCreated is ignored when Home is on top`() {
        assertNull(reduce(listOf(AppKey.Home), NavEvent.RoomCreated("x")))
    }

    // 頂端不是 CreateRoom（已經換過，重建後重送）
    @Test
    fun `RoomCreated is ignored when the Room is already on top`() {
        assertNull(reduce(listOf(AppKey.Home, AppKey.Room("x")), NavEvent.RoomCreated("x")))
    }

    // 頂端不是 CreateRoom（登出區）
    @Test
    fun `RoomCreated is ignored in the logged-out area`() {
        assertNull(reduce(listOf(AppKey.Login), NavEvent.RoomCreated("x")))
    }

    // 建立頁按返回回到 Home
    @Test
    fun `Back pops CreateRoom`() {
        assertEquals(
            listOf(AppKey.Home),
            reduce(listOf(AppKey.Home, AppKey.CreateRoom), NavEvent.Back)
        )
    }

    // 已登入：保留使用者在建立頁的位置
    @Test
    fun `LoggedIn keeps the user's position in CreateRoom`() {
        assertNull(
            reduce(
                listOf(AppKey.Home, AppKey.CreateRoom),
                NavEvent.SessionChanged(SessionState.LoggedIn)
            )
        )
    }

    // 登出：建立頁被丟掉
    @Test
    fun `LoggedOut drops CreateRoom and replaces with Login`() {
        assertEquals(
            listOf(AppKey.Login),
            reduce(
                listOf(AppKey.Home, AppKey.CreateRoom),
                NavEvent.SessionChanged(SessionState.LoggedOut)
            ),
        )
    }
}
