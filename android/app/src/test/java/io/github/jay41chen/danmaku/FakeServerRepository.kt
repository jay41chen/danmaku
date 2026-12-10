package io.github.jay41chen.danmaku

import io.github.jay41chen.danmaku.domain.repository.ServerRepository
import kotlinx.coroutines.delay

// WakeGate 測試共用：ok 控制 ping 回成功還是失敗，pingDelayMillis 模擬回應時間，pingCalls 記錄 ping 被呼叫幾次
class FakeServerRepository : ServerRepository {
    var ok = false
    var pingDelayMillis = 0L

    var pingCalls = 0
        private set

    override suspend fun ping(): Boolean {
        pingCalls++
        delay(pingDelayMillis)
        return ok
    }
}
