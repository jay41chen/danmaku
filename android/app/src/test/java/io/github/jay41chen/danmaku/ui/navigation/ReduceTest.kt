package io.github.jay41chen.danmaku.ui.navigation

import io.github.jay41chen.danmaku.ui.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReduceTest {
    private val roomA = AppKey.Room("a")
    private val roomB = AppKey.Room("b")
    private val home = AppKey.Home
    private val createRoom = AppKey.CreateRoom

    // 測試用：以指定的 session 套用事件
    private fun run(
        stack: List<AppKey>,
        event: NavEvent,
        session: SessionState = SessionState.LoggedIn,
    ) = reduce(stack, session, event)

    private fun sync(stack: List<AppKey>, session: SessionState) =
        reduce(stack, session, NavEvent.SessionChanged(session))

    // ---- Back ----

    // 正常返回
    @Test
    fun `Back pops Room`() {
        assertEquals(listOf(home), run(listOf(home, roomA), NavEvent.Back))
    }

    // 建立頁按返回回到 Home
    @Test
    fun `Back pops CreateRoom`() {
        assertEquals(listOf(home), run(listOf(home, createRoom), NavEvent.Back))
    }

    // 登入頁按返回：維持訪客，回到 Home
    @Test
    fun `Back pops Login and stays guest`() {
        assertEquals(
            listOf(home),
            run(listOf(home, AppKey.Login(createRoom)), NavEvent.Back, SessionState.LoggedOut),
        )
    }

    // 只剩一頁（連點 ← 的第二下）
    @Test
    fun `Back keeps the last page Home`() {
        assertNull(run(listOf(home), NavEvent.Back))
    }

    // ---- OpenRoom ----

    // 正常進房
    @Test
    fun `OpenRoom from Home pushes Room`() {
        assertEquals(listOf(home, roomA), run(listOf(home), NavEvent.OpenRoom("a")))
    }

    // 訪客也能看房間
    @Test
    fun `OpenRoom from Home pushes Room for a guest`() {
        assertEquals(
            listOf(home, roomA),
            run(listOf(home), NavEvent.OpenRoom("a"), SessionState.LoggedOut),
        )
    }

    // 頂端不是 Home（連點同一間）
    @Test
    fun `OpenRoom is ignored when already in the same Room`() {
        assertNull(run(listOf(home, roomA), NavEvent.OpenRoom("a")))
    }

    // 頂端不是 Home（轉場中點了另一間）
    @Test
    fun `OpenRoom is ignored when another Room is on top`() {
        assertNull(run(listOf(home, roomA), NavEvent.OpenRoom(roomB.publicId)))
    }

    // 頂端不是 Home（登入頁）
    @Test
    fun `OpenRoom is ignored when Login is on top`() {
        assertNull(run(listOf(home, AppKey.Login()), NavEvent.OpenRoom("a"), SessionState.LoggedOut))
    }

    // ---- RoomCreated ----

    // 建立成功：建立頁換成新房間頁，返回會回 Home
    @Test
    fun `RoomCreated swaps the CreateRoom page for the Room page`() {
        assertEquals(
            listOf(home, AppKey.Room("x")),
            run(listOf(home, createRoom), NavEvent.RoomCreated("x")),
        )
    }

    // 頂端不是 CreateRoom（Home）
    @Test
    fun `RoomCreated is ignored when Home is on top`() {
        assertNull(run(listOf(home), NavEvent.RoomCreated("x")))
    }

    // 頂端不是 CreateRoom（已經換過，重建後重送）
    @Test
    fun `RoomCreated is ignored when the Room is already on top`() {
        assertNull(run(listOf(home, AppKey.Room("x")), NavEvent.RoomCreated("x")))
    }

    // ---- OpenCreateRoom ----

    // 已登入：開建立房間頁
    @Test
    fun `OpenCreateRoom when LoggedIn from Home pushes CreateRoom`() {
        assertEquals(
            listOf(home, createRoom),
            run(listOf(home), NavEvent.OpenCreateRoom, SessionState.LoggedIn),
        )
    }

    // 訪客：先去登入頁，登入後接著去建立房間頁
    @Test
    fun `OpenCreateRoom when LoggedOut from Home pushes Login with redirect`() {
        assertEquals(
            listOf(home, AppKey.Login(redirectTo = createRoom)),
            run(listOf(home), NavEvent.OpenCreateRoom, SessionState.LoggedOut),
        )
    }

    // 還不知道登入狀態：不動
    @Test
    fun `OpenCreateRoom when Loading is ignored`() {
        assertNull(run(listOf(home), NavEvent.OpenCreateRoom, SessionState.Loading))
    }

    // 頂端不是 Home（連點「建立房間」）
    @Test
    fun `OpenCreateRoom is ignored when CreateRoom is already on top`() {
        assertNull(run(listOf(home, createRoom), NavEvent.OpenCreateRoom))
    }

    // 頂端不是 Home（房間頁）
    @Test
    fun `OpenCreateRoom is ignored when Room is on top`() {
        assertNull(run(listOf(home, roomA), NavEvent.OpenCreateRoom))
    }

    // 頂端不是 Home（登入頁，連點）
    @Test
    fun `OpenCreateRoom is ignored when Login is on top`() {
        assertNull(
            run(
                listOf(home, AppKey.Login(createRoom)),
                NavEvent.OpenCreateRoom,
                SessionState.LoggedOut,
            )
        )
    }

    // ---- OpenLogin ----

    // 訪客在 Home 按「登入」
    @Test
    fun `OpenLogin when LoggedOut from Home pushes Login`() {
        assertEquals(
            listOf(home, AppKey.Login()),
            run(listOf(home), NavEvent.OpenLogin, SessionState.LoggedOut),
        )
    }

    // 訪客在房間頁也能開登入頁（B1 會用）
    @Test
    fun `OpenLogin when LoggedOut from Room pushes Login`() {
        assertEquals(
            listOf(home, roomA, AppKey.Login()),
            run(listOf(home, roomA), NavEvent.OpenLogin, SessionState.LoggedOut),
        )
    }

    // 登入頁已在頂端（連點）
    @Test
    fun `OpenLogin is ignored when Login is already on top`() {
        assertNull(
            run(listOf(home, AppKey.Login()), NavEvent.OpenLogin, SessionState.LoggedOut)
        )
    }

    // 已登入：不用登入
    @Test
    fun `OpenLogin when LoggedIn is ignored`() {
        assertNull(run(listOf(home), NavEvent.OpenLogin, SessionState.LoggedIn))
    }

    // 還不知道登入狀態：不動
    @Test
    fun `OpenLogin when Loading is ignored`() {
        assertNull(run(listOf(home), NavEvent.OpenLogin, SessionState.Loading))
    }

    // ---- SessionChanged(LoggedIn) ----

    // 登入成功：登入頁換成原本要去的頁面
    @Test
    fun `LoggedIn pops Login and pushes redirect`() {
        assertEquals(
            listOf(home, createRoom),
            sync(listOf(home, AppKey.Login(createRoom)), SessionState.LoggedIn),
        )
    }

    // 登入成功：沒有 redirect，單純 pop
    @Test
    fun `LoggedIn pops Login without redirect`() {
        assertEquals(listOf(home), sync(listOf(home, AppKey.Login()), SessionState.LoggedIn))
    }

    // 登入成功：從房間頁開的登入頁，pop 後回到房間
    @Test
    fun `LoggedIn pops Login on top of Room`() {
        assertEquals(
            listOf(home, roomA),
            sync(listOf(home, roomA, AppKey.Login()), SessionState.LoggedIn),
        )
    }

    // 已登入且在 Home：不動
    @Test
    fun `LoggedIn keeps Home`() {
        assertNull(sync(listOf(home), SessionState.LoggedIn))
    }

    // 已登入且在房間：保留使用者的位置
    @Test
    fun `LoggedIn keeps the user's position in Room`() {
        assertNull(sync(listOf(home, roomA), SessionState.LoggedIn))
    }

    // 冪等（Q834）：套用一次之後再套一次必須回 null（旋轉重送）
    @Test
    fun `LoggedIn is idempotent`() {
        val once = sync(listOf(home, AppKey.Login(createRoom)), SessionState.LoggedIn)!!
        assertNull(sync(once, SessionState.LoggedIn))
    }

    // ---- SessionChanged(LoggedOut) ----

    // 登出：需要登入的頁面被丟掉
    @Test
    fun `LoggedOut drops CreateRoom`() {
        assertEquals(listOf(home), sync(listOf(home, createRoom), SessionState.LoggedOut))
    }

    // 防禦：只有一頁且是受保護頁面，移除後為空 → [Home]
    @Test
    fun `LoggedOut on a lone CreateRoom falls back to Home`() {
        assertEquals(listOf(home), sync(listOf(createRoom), SessionState.LoggedOut))
    }

    // 訪客在 Home：不動
    @Test
    fun `LoggedOut keeps Home`() {
        assertNull(sync(listOf(home), SessionState.LoggedOut))
    }

    // 訪客留在房間
    @Test
    fun `LoggedOut keeps a guest in Room`() {
        assertNull(sync(listOf(home, roomA), SessionState.LoggedOut))
    }

    // 登入頁不受影響
    @Test
    fun `LoggedOut keeps Login`() {
        assertNull(sync(listOf(home, AppKey.Login()), SessionState.LoggedOut))
    }

    // 冪等：套用一次之後再套一次必須回 null
    @Test
    fun `LoggedOut is idempotent`() {
        val once = sync(listOf(home, createRoom), SessionState.LoggedOut)!!
        assertNull(sync(once, SessionState.LoggedOut))
    }

    // ---- SessionChanged(Loading) ----

    // 還不知道登入狀態：任何 stack 都不動
    @Test
    fun `Loading keeps any stack`() {
        val stacks = listOf(
            listOf(home),
            listOf(home, roomA),
            listOf(home, createRoom),
            listOf(home, AppKey.Login(createRoom)),
        )
        for (stack in stacks) {
            assertNull("$stack", sync(stack, SessionState.Loading))
        }
    }
}
