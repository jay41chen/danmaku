package io.github.jay41chen.danmaku.ui.navigation

import io.github.jay41chen.danmaku.ui.session.SessionState

sealed interface NavEvent {
    // Home 點了某間房
    data class OpenRoom(val publicId: String) : NavEvent

    // Home 按「建立房間」
    data object OpenCreateRoom : NavEvent

    // 建立房間成功；Route 可能因重建重送
    data class RoomCreated(val publicId: String) : NavEvent

    // 房間頁、建立房間頁的 ←、系統返回
    data object Back : NavEvent

    // Home 的「登入」按鈕（之後訪客點送出也會用）
    data object OpenLogin : NavEvent

    // 登入狀態改變或畫面重建；是「狀態」不是「命令」，同一個狀態可能重送（轉向）
    data class SessionChanged(val session: SessionState) : NavEvent
}

// 需要登入的頁面清單；全專案唯一一處，新增受保護頁面只改這裡
private val AppKey.requiresLogin: Boolean
    get() = this == AppKey.CreateRoom

// 導航的唯一入口：所有導航事件（點房間、返回、登入、session 改變）都經過這裡。
// 輸入目前的 stack、登入狀態與事件；回傳 null = 不用動；非 null = DanmakuNavHost 把整個 stack 換成這個。
// 不變式：Back 不 pop 最後一頁；OpenRoom 只在頂端是 Home 時有效；SessionChanged 見 syncSession。
internal fun reduce(stack: List<AppKey>, session: SessionState, event: NavEvent): List<AppKey>? =
    when (event) {
        NavEvent.Back -> back(stack)
        is NavEvent.OpenRoom -> openRoom(stack, event.publicId)
        NavEvent.OpenCreateRoom -> openCreateRoom(stack, session)
        NavEvent.OpenLogin -> openLogin(stack, session)
        is NavEvent.RoomCreated -> roomCreated(stack, event.publicId)
        is NavEvent.SessionChanged -> syncSession(stack, event.session)
    }

// 命令：返回上一頁。只剩一頁時不動（連點 ← 的第二下；root 的系統返回由 Activity 結束）
private fun back(stack: List<AppKey>): List<AppKey>? =
    if (stack.size > 1) stack.dropLast(1) else null

// 命令：開房間。只有頂端是 Home 時有效，擋掉連點同一間、轉場中點另一間、登出區
private fun openRoom(stack: List<AppKey>, publicId: String): List<AppKey>? =
    if (stack.lastOrNull() == AppKey.Home) stack + AppKey.Room(publicId) else null

// 命令：開建立房間頁；規格見 ReduceTest 的 OpenCreateRoom 案例；DanmakuNavHost 把 Home 的按鈕事件送進來
private fun openCreateRoom(stack: List<AppKey>, session: SessionState): List<AppKey>? {
    return if (stack.lastOrNull() == AppKey.Home) {
        when (session) {
            SessionState.LoggedIn -> stack + AppKey.CreateRoom
            SessionState.Loading -> null
            SessionState.LoggedOut -> stack + AppKey.Login(AppKey.CreateRoom)
        }
    } else {
        null
    }
}

// 命令：開登入頁；規格見 ReduceTest 的 OpenLogin 案例；DanmakuNavHost 把 Home 的「登入」按鈕事件送進來
private fun openLogin(stack: List<AppKey>, session: SessionState): List<AppKey>? {
    // 只有登出狀態、且頂端不是任何 Login 頁（不論 redirect）才開
    return if (session is SessionState.LoggedOut && stack.lastOrNull() !is AppKey.Login) {
        stack + AppKey.Login()
    } else {
        null
    }
}

// 命令：建立房間成功後換成該房間頁；規格見 ReduceTest 的 RoomCreated 案例；DanmakuNavHost 把 Route 的通知送進來
private fun roomCreated(stack: List<AppKey>, publicId: String): List<AppKey>? {
    // 建立成功後，createRoom就可以pop掉
    return if (stack.lastOrNull() == AppKey.CreateRoom) stack.dropLast(1) + AppKey.Room(publicId) else null
}

private fun syncSession(stack: List<AppKey>, session: SessionState): List<AppKey>? {
    return when (session) {
        SessionState.Loading -> null
        SessionState.LoggedIn -> {
            // 頂端是 Login：pop 掉，有 redirectTo 就接著 push
            val last = stack.lastOrNull()
            if (last is AppKey.Login) {
                val result = stack.dropLast(1)
                if (last.redirectTo != null) result + last.redirectTo else result
            } else {
                null
            }
        }

        SessionState.LoggedOut -> {
            // 移除所有 `requiresLogin` 的頁面
            val kept = stack.filterNot { it.requiresLogin }
            if (kept.size == stack.size) {
                null
            } else kept.ifEmpty {
                listOf(AppKey.Home)
            }
        }
    }
}
