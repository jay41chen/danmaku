package io.github.jay41chen.danmaku.data.remote.realtime

// 即時連線相關的時間參數（RealtimeManager 的重連等待與背景寬限、MessageRepositoryImpl 的 resync 重抓延遲與抓歷史失敗的重試等待）；正式值由 DI 提供，測試換成很短的值
internal data class RealtimeConfig(
    // 第 attempt 次（從 0 起算）連續失敗後，要等幾毫秒再重試；兩處共用：WebSocket 重連、MessageRepositoryImpl.historyEvent 抓歷史失敗的重試（retry 0..2）。改重連的 backoff，抓歷史的重試等待也會跟著變
    val backoff: (attempt: Int) -> Long,
    // 進背景後等多久才關連線；這段時間內回前景就不斷線
    val backgroundGraceMillis: Long,
    // 最後一個房間 collector 離開後，連線再留多久才關；這段時間內進另一間房會在同一條連線上 leave / join，不用重開 socket（背景的寬限是另一件事：backgroundGraceMillis）
    val roomSwitchGraceMillis: Long,
    // 最後一個 resync 之後，等多久才重抓歷史（延遲內又收到 resync 就重新計時）；每次呼叫可以回傳不同的值
    val resyncDelayMillis: () -> Long,
    // 抓歷史、抓房間資料收到 429 時，在 server 給的 Retry-After 之上再多等幾毫秒（錯開同時到期的人）；每次呼叫可以回傳不同的值
    val rateLimitJitterMillis: () -> Long,
    // 送出 join 後，等多久收不到 join_ok 就當作這次 join 失敗；server join 約 400 ms（查房間 GetRoom、加入 JoinRoom 各有 200 ms 的 wsJoinTimeout）、驗證查 DB 最多 3 秒（wsAuthDBTimeout），所以 5 秒夠安全（跟 web 的 JOIN_TIMEOUT_MS 一致）
    val joinTimeoutMillis: Long,
)
