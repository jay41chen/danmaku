package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.ServerRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// WakeServerUseCase 的規格：
//   每次失敗後等 2 秒再 ping；第一次成功就立刻回 true；整輪超過 90 秒回 false（含取消還在等的 ping）
@OptIn(ExperimentalCoroutinesApi::class)
class WakeServerUseCaseTest {

    // 依序回傳 results，用完後一直回 whenExhausted；hang = true 時 ping 永遠不回來
    private class FakeServerRepository(
        private val results: List<Boolean> = emptyList(),
        private val whenExhausted: Boolean = false,
        private val hang: Boolean = false,
    ) : ServerRepository {
        var calls = 0
            private set

        override suspend fun ping(): Boolean {
            if (hang) awaitCancellation()
            val result = results.getOrElse(calls) { whenExhausted }
            calls++
            return result
        }
    }

    @Test
    fun run_firstPingOk_returnsTrueImmediately() = runTest {
        val repo = FakeServerRepository(results = listOf(true))

        assertEquals(true, WakeServerUseCase(repo).execute())
        assertEquals(1, repo.calls)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun run_failTwiceThenOk_waitsTwoSecondsBetweenPings() = runTest {
        val repo = FakeServerRepository(results = listOf(false, false, true))

        assertEquals(true, WakeServerUseCase(repo).execute())
        assertEquals(3, repo.calls)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    // timeout：若 ping 間隔的 delay 被拿掉，迴圈不再 suspend，測試會無限跑；要讓它失敗而不是卡住
    @Test(timeout = 10_000)
    fun run_alwaysFails_givesUpAtDeadline() = runTest {
        val repo = FakeServerRepository(whenExhausted = false)

        assertEquals(false, WakeServerUseCase(repo).execute())
        assertEquals(90_000L, testScheduler.currentTime)
        // t = 0, 2, …, 88 秒各 ping 一次共 45 次；90 秒時 deadline 在 delay 中觸發
        assertEquals(45, repo.calls)
    }

    // ping 卡住不回來：deadline 要能取消它，不能卡到永遠
    @Test
    fun run_pingNeverReturns_givesUpAtDeadline() = runTest {
        val repo = FakeServerRepository(hang = true)

        assertEquals(false, WakeServerUseCase(repo).execute())
        assertEquals(90_000L, testScheduler.currentTime)
    }
}
