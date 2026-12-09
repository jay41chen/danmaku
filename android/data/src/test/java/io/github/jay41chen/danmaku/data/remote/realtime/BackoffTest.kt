package io.github.jay41chen.danmaku.data.remote.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {
    private fun jitter(attempt: Int, random: Double) = equalJitter(attempt, 1_000, 32_000, random)

    // 驗證 random = 0：結果剛好是 base 的一半
    @Test
    fun attempt0_randomZero_isHalfOfBase() {
        assertEquals(500L, jitter(0, 0.0))
    }

    // 驗證 random 接近 1：結果接近 base 但不到 base
    @Test
    fun attempt0_randomNearOne_isJustBelowBase() {
        val result = jitter(0, 0.999)
        assertTrue("result=$result", result in 998L..999L)
    }

    // 驗證每失敗一次 base 加倍
    @Test
    fun attempt3_randomZero_isHalfOf8000() {
        assertEquals(4_000L, jitter(3, 0.0))
    }

    // 驗證 base 超過 cap 時以 cap 計算
    @Test
    fun attempt10_randomZero_isHalfOfCap() {
        assertEquals(16_000L, jitter(10, 0.0))
    }

    // 驗證 attempt 很大時不溢位，仍以 cap 計算
    @Test
    fun attempt100_noOverflow_cappedAtCap() {
        assertEquals(16_000L, jitter(100, 0.0))
        val result = jitter(100, 0.999)
        assertTrue("result=$result", result in 16_000L until 32_000L)
    }

    // 驗證各種 attempt、random 下結果都在 [base / 2, base)
    @Test
    fun result_alwaysWithinHalfBaseAndBase() {
        for (attempt in listOf(0, 1, 2, 5, 6, 7, 20, 62, 63, 64, 1_000)) {
            val base = minOf(32_000L, 1_000L shl minOf(attempt, 20))
            for (random in listOf(0.0, 0.25, 0.5, 0.999)) {
                val result = jitter(attempt, random)
                assertTrue("attempt=$attempt random=$random result=$result base=$base", result >= base / 2 && result < base)
            }
        }
    }
}
