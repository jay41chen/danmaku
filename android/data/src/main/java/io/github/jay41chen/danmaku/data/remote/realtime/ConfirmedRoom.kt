package io.github.jay41chen.danmaku.data.remote.realtime

// 一個 frame 加上「它到達時 server 已經確認的房間」
internal data class RoomFrame(val room: String?, val frame: ServerFrame)

/**
 * 依 server 回的 frame 算出「server 目前確認這條連線在哪間房」。
 *
 * 用法：RealtimeManager 每收到一個 server frame 就呼叫一次，結果拿來標記之後的 [RoomFrame]。
 *
 * @param current 收到這個 frame 之前確認的房間；null 代表不在任何房。
 * @param frame 剛收到的 server frame。
 * @return 收到 frame 之後確認的房間。
 */
internal fun nextConfirmedRoom(current: String?, frame: ServerFrame): String? {
    // message frame 不帶房間；server 的 join_ok / leave_ok 跟廣播在同一條有序的串流裡，
    // 所以以它們為界：之後到的訊息屬於這間房。不能用 client 送出 join 的時間點，server 那時可能還在送上一間房的訊息
    return when (frame) {
        is ServerFrame.JoinOk -> frame.room
        is ServerFrame.LeaveOk -> null
        else -> current
    }
}
