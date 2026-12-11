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

    // Home 的「登入」按鈕、帳號選單的「新增帳號」（已登入時也可開）
    data object OpenLogin : NavEvent

    // Login 頁登入成功時送；是命令
    data object LoginSucceeded : NavEvent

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
        NavEvent.OpenLogin -> openLogin(stack)
        NavEvent.LoginSucceeded -> loginSucceeded(stack)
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

// 命令：開登入頁（訪客登入，或已登入時新增帳號）；頂端已是任何 Login 頁時回 null，其他情況回 push 後的 stack
private fun openLogin(stack: List<AppKey>): List<AppKey>? {
    // 不查 session：已登入時也能開，就是「新增帳號」；只擋頂端已是 Login（連點 / 重複開）
    return if (stack.lastOrNull() is AppKey.Login) null else stack + AppKey.Login()
}

// 命令：建立房間成功後換成該房間頁；規格見 ReduceTest 的 RoomCreated 案例；DanmakuNavHost 把 Route 的通知送進來
private fun roomCreated(stack: List<AppKey>, publicId: String): List<AppKey>? {
    // 建立成功後，createRoom就可以pop掉
    return if (stack.lastOrNull() == AppKey.CreateRoom) stack.dropLast(1) + AppKey.Room(publicId) else null
}

// 命令：Login 頁登入成功後離開登入頁；頂端不是 Login（使用者已離開）回 null，否則回新 stack
private fun loginSucceeded(stack: List<AppKey>): List<AppKey>? {
    // 不看 session：多帳號時 session 可能一直是 LoggedIn（登入的是另一個帳號），所以以 Login 頁自己送的命令為準
    // 頂端不是 Login：使用者已經離開登入頁，回應才回來，不動
    val login = stack.lastOrNull() as? AppKey.Login ?: return null
    // 有 redirectTo 就接著去當初要求登入的頁面（例如 CreateRoom）；沒有就只 pop
    return stack.dropLast(1) + listOfNotNull(login.redirectTo)
}

// 狀態：session 改變或畫面重建時對一下 stack；Loading 不動；LoggedOut 移除受保護頁面；LoggedIn 不動（離開 Login 由 LoginSucceeded 負責）
private fun syncSession(stack: List<AppKey>, session: SessionState): List<AppKey>? {
    return when (session) {
        // Loading 不動（還不知道登入狀態）。
        // LoggedIn 也不動：離開 Login 只由 LoginSucceeded 負責；若這裡也 pop Login，
        // 旋轉 / 程序被殺後重送的 SessionChanged(LoggedIn) 會把「新增帳號」的 Login 頁拿掉（Q875）
        SessionState.Loading,
        SessionState.LoggedIn -> null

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
