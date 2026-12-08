package io.github.jay41chen.danmaku.data.remote.realtime

// 使用者「想要」的狀態：用哪個 token（null = 訪客）、在哪間房（null = 不在任何房）
// 不用預設 toString：token 不能進 log
internal data class DesiredState(val token: String?, val room: String?) {
    override fun toString(): String =
        "DesiredState(token=${if (token == null) "null" else "***"}, room=$room)"
}

// 這條連線上「已經送出去」的狀態：sentToken 是最後一次送出 auth 的 token，requestedRoom 是最後一次送出 join 的房
internal data class SocketState(val sentToken: String?, val requestedRoom: String?) {
    override fun toString(): String =
        "SocketState(sentToken=${if (sentToken == null) "null" else "***"}, requestedRoom=$requestedRoom)"
}

// 讓連線追上 DesiredState 要做的事
internal sealed interface ReconcilePlan {
    // 這條連線不能繼續用，要關掉重連
    data object Reconnect : ReconcilePlan

    // 依序送出 frames 後，連線的狀態會變成 next（frames 可以是空的）
    data class Send(val frames: List<ClientFrame>, val next: SocketState) : ReconcilePlan
}

/**
 * 比較「想要的狀態」和「連線目前的狀態」，算出要送哪些 frame。
 *
 * 用法：RealtimeManager 在 token 或房間改變時呼叫，依回傳值送 frame 或重連。
 *
 * @param desired 使用者現在想要的 token 和房間。
 * @param current 這條連線已經送出去的 token 和房間。
 * @return [ReconcilePlan.Reconnect]（要關掉重連），或 [ReconcilePlan.Send]（依序送 frames，之後連線狀態是 next）。
 */
internal fun reconcile(desired: DesiredState, current: SocketState): ReconcilePlan {
    if (desired.token == null && current.sentToken != null) {
        // server 沒有 logout frame，連線的身分只能靠 auth 改；要變回訪客只能關掉重連，所以這條優先於其他規則
        return ReconcilePlan.Reconnect
    }
    val frames = mutableListOf<ClientFrame>()
    if (desired.token != null && desired.token != current.sentToken) {
        // token 換了（登入、refresh、換帳號）→ 送 auth；排在 join 前面：server 依序處理 frame，處理 join 時連線已經有身分，user_hidden 才不會送給被 ban 的本人
        frames.add(ClientFrame.Auth(desired.token))
    }
    if (desired.room != current.requestedRoom) {
        // 想要的房間跟已請求的不同；一條連線同時只能在一間房，所以先 leave 再 join
        if (current.requestedRoom != null) {
            frames.add(ClientFrame.Leave)
        }
        if (desired.room != null) {
            frames.add(ClientFrame.Join(desired.room))
        }
    }
    return ReconcilePlan.Send(
        frames,
        SocketState(sentToken = desired.token, requestedRoom = desired.room)
    )
}
