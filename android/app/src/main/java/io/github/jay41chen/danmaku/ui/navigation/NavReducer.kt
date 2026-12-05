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

    // 登入狀態改變或畫面重建；是「狀態」不是「命令」，同一個狀態可能重送（轉向）
    data class SessionChanged(val session: SessionState) : NavEvent
}

// stack 是否在登出區（只有登入頁）；不是的話就是登入區（Home 開頭、使用者點出來的那一疊）
private val List<AppKey>.inLoggedOutArea: Boolean
    get() = AppKey.Login in this

// 導航的唯一入口：所有導航事件（點房間、返回、session 改變）都經過這裡。
// 輸入目前的 stack 與事件；回傳 null = 不用動；非 null = DanmakuNavHost 把整個 stack 換成這個。
// 不變式：Back 不 pop 最後一頁；OpenRoom 只在頂端是 Home 時有效；SessionChanged 見 syncSession。
internal fun reduce(stack: List<AppKey>, event: NavEvent): List<AppKey>? =
    when (event) {
        NavEvent.Back -> back(stack)
        is NavEvent.OpenRoom -> openRoom(stack, event.publicId)
        NavEvent.OpenCreateRoom -> openCreateRoom(stack)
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
private fun openCreateRoom(stack: List<AppKey>): List<AppKey>? {
    return if (stack.lastOrNull() == AppKey.Home) stack + AppKey.CreateRoom else null
}

// 命令：建立房間成功後換成該房間頁；規格見 ReduceTest 的 RoomCreated 案例；DanmakuNavHost 把 Route 的通知送進來
private fun roomCreated(stack: List<AppKey>, publicId: String): List<AppKey>? {
    // 建立成功後，createRoom就可以pop掉
    return if (stack.lastOrNull() == AppKey.CreateRoom) stack.dropLast(1) + AppKey.Room(publicId) else null
}

// 檢查（不是命令）：stack 所在的區域和登入狀態一致嗎？一致回 null；不一致換成該區的起點。
// 轉向時同一個 session 會重送，所以「一致 → 不動」不能省，否則房間頁轉向會被丟回 Home（Q825）。
//   session ＼ 目前在   登出區 [Login]   登入區 [Home, ...]
//   Loading             不動             不動
//   LoggedOut           不動             → [Login]
//   LoggedIn            → [Home]         不動
private fun syncSession(stack: List<AppKey>, session: SessionState): List<AppKey>? =
    when (session) {
        SessionState.Loading -> null
        SessionState.LoggedOut -> if (stack.inLoggedOutArea) null else listOf(AppKey.Login)
        SessionState.LoggedIn -> if (stack.inLoggedOutArea) listOf(AppKey.Home) else null
    }
