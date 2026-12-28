package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.ServerRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

// 失敗後等 2 秒再 ping 一次
private const val PING_INTERVAL_MILLIS = 2_000L

// [免費方案] 免費主機閒置 15 分鐘後休眠，冷啟動要 30–60 秒，所以整輪 deadline 抓 90 秒；
// 數值和 web 的 WakeGate.tsx 一致
private const val DEADLINE_MILLIS = 90_000L

// 一直 ping 到 server 醒來，或超過 deadline 放棄
class WakeServerUseCase @Inject constructor(private val repo: ServerRepository) {
    /**
     * @return true = server 在 deadline 內回應了；false = 超時（deadline 也會取消還在等的那一次 ping）
     */
    suspend fun execute(): Boolean {
        return withTimeoutOrNull(DEADLINE_MILLIS) {
            while (!repo.ping()) delay(PING_INTERVAL_MILLIS)
            true
        } ?: false
    }
}
