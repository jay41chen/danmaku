package io.github.jay41chen.danmaku.data.remote.realtime

// 即時連線相關的時間參數（RealtimeManager 的重連與背景寬限、MessageRepositoryImpl 的 resync 重抓延遲）；正式值由 DI 提供，測試換成很短的值
internal data class RealtimeConfig(
    // 第 attempt 次（從 0 起算）連續失敗後，重連前要等幾毫秒
    val backoff: (attempt: Int) -> Long,
    // 進背景後等多久才關連線；這段時間內回前景就不斷線
    val backgroundGraceMillis: Long,
    // 收到 resync 後，等多久才重抓歷史；每次呼叫可以回傳不同的值
    val resyncDelayMillis: () -> Long,
    // 送出 join 後，等多久收不到 join_ok 就當作這次 join 失敗；server join 約 400 ms（查房間 GetRoom、加入 JoinRoom 各有 200 ms 的 wsJoinTimeout）、驗證查 DB 最多 3 秒（wsAuthDBTimeout），所以 5 秒夠安全（跟 web 的 JOIN_TIMEOUT_MS 一致）
    val joinTimeoutMillis: Long,
)
