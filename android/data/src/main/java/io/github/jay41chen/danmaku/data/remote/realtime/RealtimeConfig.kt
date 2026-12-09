package io.github.jay41chen.danmaku.data.remote.realtime

// RealtimeManager 的時間參數；正式值由 DI 提供，測試換成很短的值（測試跑真實時間）
internal data class RealtimeConfig(
    // 第 attempt 次（從 0 起算）連續失敗後，重連前要等幾毫秒
    val backoff: (attempt: Int) -> Long,
    // 進背景後等多久才關連線；這段時間內回前景就不斷線
    val backgroundGraceMillis: Long,
)
