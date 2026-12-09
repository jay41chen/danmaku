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

/**
 * 我們請求的 join 是否已經有結果（沒請求、server 已確認、或被 room_not_found 拒絕）。
 *
 * @param sent 這條連線已經送出去的狀態（看 requestedRoom）。
 * @param confirmed server 目前確認這條連線在哪間房；null = 不在任何房。
 * @param rejected server 回 ws_room_not_found 的那間房；null = 沒有被拒絕過。
 * @return true = 不用再等了；false = 請求了房間但 server 還沒確認也沒拒絕。
 */
internal fun joinSettled(sent: SocketState, confirmed: String?, rejected: String?): Boolean =
    // 送出 ≠ 完成：server 可能默默丟掉超過每秒 5 個的 frame（server/internal/handler/ws_session.go:25-29）、
    // 回 ws_join_unavailable（Redis 有問題）或 ws_already_in_room（Leave 被丟掉）。
    // 這些都不特別處理，由呼叫端的 timeout 一併涵蓋；rejected（ws_room_not_found）代表不用再等了。
    // known issue：server 的 ws_room_not_found 不帶房間名，handler 記的是收到當下的 requestedRoom；
    // 如果它晚到（進了不存在的 X 馬上換到 Y），會被記成 Y，若 Join(Y) 又剛好被丟掉，這條連線就不會再重送 Y，要等重連。
    // 要同時成立好幾個條件，機率很低，接受（B3b Judge）
    sent.requestedRoom == null ||
        sent.requestedRoom == confirmed ||
        sent.requestedRoom == rejected
