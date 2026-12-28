package io.github.jay41chen.danmaku.ui.room

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuLanesTest {
    private val W = 1000f
    private val T = 8000L
    private val gap = 16f

    // 前一則：t=0 起飛、寬 100
    private val prev = LaneItem(start = 0, width = 100f)

    @Test
    fun canPlace_emptyLane_isTrue() {
        assertTrue(canPlace(null, 100f, 0, W, T, gap))
    }

    // 前一則已整個飛完（t2 >= start + T）
    @Test
    fun canPlace_prevAlreadyGone_isTrue() {
        assertTrue(canPlace(prev, 5000f, 8000, W, T, gap))
    }

    // v1 = 1100/8000 = 0.1375 px/ms；t2=100 時只走 13.75，< 100 + 16：尾巴還沒進場完
    @Test
    fun canPlace_prevTailNotEnteredYet_isFalse() {
        assertFalse(canPlace(prev, 100f, 100, W, T, gap))
    }

    // t2=1000：v1 * 1000 = 137.5 >= 116，進場條件過；同寬 → 出場條件 1000 + 8000 >= 8000 也過
    @Test
    fun canPlace_enteredAndNotCatchingUp_isTrue() {
        assertTrue(canPlace(prev, 100f, 1000, W, T, gap))
    }

    // 進場條件剛好等於邊界（>=）：v1 * t = 116 → t = 116 / 0.1375 = 843.63，取 844 過、843 不過
    @Test
    fun canPlace_entryBoundary() {
        assertFalse(canPlace(prev, 100f, 843, W, T, gap))
        assertTrue(canPlace(prev, 100f, 844, W, T, gap))
    }

    // 新的很長 → 飛得快，頭會在前一則離場前追上：t2=1000、w2=10000 → v2 = 11000/8000 = 1.375，
    // 頭到左緣時間 1000 + 1000/1.375 = 1727 < 8000
    @Test
    fun canPlace_fasterNewOneCatchesUp_isFalse() {
        assertFalse(canPlace(prev, 10000f, 1000, W, T, gap))
    }

    @Test
    fun pickLane_allEmpty_picksFirst() {
        assertEquals(0, pickLane(List(DANMAKU_MAX_LANE_COUNT) { null }, 100f, 0, W, T, false, gap))
    }

    // 第 0 條放不下、第 1 條空：回傳編號最小且放得下的
    @Test
    fun pickLane_firstBusy_picksNextFree() {
        val lanes = listOf(prev, null, null)
        assertEquals(1, pickLane(lanes, 100f, 100, W, T, false, gap))
    }

    @Test
    fun pickLane_allFull_notForce_returnsNull() {
        val lanes = listOf(prev, prev)
        assertNull(pickLane(lanes, 100f, 100, W, T, false, gap))
    }

    // force 時塞進最早發射的那條
    @Test
    fun pickLane_allFull_force_picksEarliestStart() {
        val lanes = listOf(LaneItem(50, 100f), LaneItem(10, 100f), LaneItem(30, 100f))
        assertEquals(1, pickLane(lanes, 100f, 100, W, T, true, gap))
    }

    @Test
    fun pickLane_noLanes_returnsNull() {
        assertNull(pickLane(emptyList(), 100f, 0, W, T, true, gap))
    }

    // 0.3 × 700 / 32 = 6.56 → 6；0.3 × 380 / 32 = 3.56 → 3（四捨五入會是 4）；0.3 × 330 / 32 = 3.09 → 3；其餘被夾到下限 2
    @Test
    fun danmakuLaneCount_clampsAndFloors() {
        val lane = 32.dp
        assertEquals(6, danmakuLaneCount(700.dp, lane))
        assertEquals(6, danmakuLaneCount(2000.dp, lane))
        assertEquals(3, danmakuLaneCount(380.dp, lane))
        assertEquals(3, danmakuLaneCount(330.dp, lane))
        assertEquals(2, danmakuLaneCount(100.dp, lane))
        assertEquals(2, danmakuLaneCount(0.dp, lane))
    }

    // 預設字體（約 24dp 高）放得下 → 維持最小高度 32；大字體（約 48dp）→ 文字高度 + 框線
    @Test
    fun danmakuLaneHeight_keepsMinimumUnlessTextIsTaller() {
        assertEquals(32.dp, danmakuLaneHeight(24.dp, 2.dp, 32.dp))
        assertEquals(32.dp, danmakuLaneHeight(30.dp, 2.dp, 32.dp))
        assertEquals(50.dp, danmakuLaneHeight(48.dp, 2.dp, 32.dp))
    }

    // 排隊超過 3000 ms 才算過期（剛好 3000 不算）
    @Test
    fun isStaleDanmaku_boundary() {
        assertFalse(isStaleDanmaku(1000, 1000 + 2999))
        assertFalse(isStaleDanmaku(1000, 1000 + 3000))
        assertTrue(isStaleDanmaku(1000, 1000 + 3001))
    }

    // W=1000、w=300、start=10_000：速度 = 1300 / 8000
    @Test
    fun danmakuX_linearFromStageWidthToMinusWidth() {
        assertEquals(1000f, danmakuX(1000f, 300f, 10_000, 10_000), 0.01f)
        assertEquals(350f, danmakuX(1000f, 300f, 10_000, 14_000), 0.01f)
        assertEquals(-300f, danmakuX(1000f, 300f, 10_000, 18_000), 0.01f)
        assertEquals(-462.5f, danmakuX(1000f, 300f, 10_000, 19_000), 0.01f)
    }

    @Test
    fun isDanmakuFinished_boundary() {
        assertFalse(isDanmakuFinished(10_000, 17_999))
        assertTrue(isDanmakuFinished(10_000, 18_000))
        assertFalse(isDanmakuFinished(10_000, 10_000))
    }
}
