package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageListScrollTest {
    // ---- isNearNewest ----

    @Test
    fun isNearNewest_atNewest_isTrue() {
        assertTrue(isNearNewest(firstVisibleIndex = 0))
    }

    @Test
    fun isNearNewest_index5_isTrue() {
        assertTrue(isNearNewest(firstVisibleIndex = 5))
    }

    @Test
    fun isNearNewest_index6_isFalse() {
        assertFalse(isNearNewest(firstVisibleIndex = 6))
    }

    // ---- shouldLoadOlder ----

    // 600 個 item，最舊那端是 index 599
    private fun shouldLoad(
        lastVisibleIndex: Int,
        totalItemCount: Int = 600,
        canLoadOlder: Boolean = true,
        olderLoadStatus: OlderLoadStatus = OlderLoadStatus.Idle,
    ) = shouldLoadOlder(lastVisibleIndex, totalItemCount, canLoadOlder, olderLoadStatus)

    @Test
    fun shouldLoadOlder_20ItemsLeft_isTrue() {
        assertTrue(shouldLoad(lastVisibleIndex = 579))
    }

    @Test
    fun shouldLoadOlder_21ItemsLeft_isFalse() {
        assertFalse(shouldLoad(lastVisibleIndex = 578))
    }

    @Test
    fun shouldLoadOlder_atOldest_isTrue() {
        assertTrue(shouldLoad(lastVisibleIndex = 599))
    }

    // 整個 list 不到 20 則：一進來就要
    @Test
    fun shouldLoadOlder_shortList_isTrue() {
        assertTrue(shouldLoad(lastVisibleIndex = 2, totalItemCount = 3))
    }

    @Test
    fun shouldLoadOlder_emptyList_isFalse() {
        assertFalse(shouldLoad(lastVisibleIndex = -1, totalItemCount = 0))
    }

    @Test
    fun shouldLoadOlder_cannotLoadOlder_isFalse() {
        assertFalse(shouldLoad(lastVisibleIndex = 599, canLoadOlder = false))
    }

    @Test
    fun shouldLoadOlder_loading_isFalse() {
        assertFalse(shouldLoad(lastVisibleIndex = 599, olderLoadStatus = OlderLoadStatus.Loading))
    }

    @Test
    fun shouldLoadOlder_failed_isFalse() {
        assertFalse(shouldLoad(lastVisibleIndex = 599, olderLoadStatus = OlderLoadStatus.Failed))
    }

    // ---- shouldShowOlderLoadRow ----

    @Test
    fun shouldShowOlderLoadRow_allStatuses() {
        assertFalse(shouldShowOlderLoadRow(OlderLoadStatus.Idle, canLoadOlder = true))
        assertFalse(shouldShowOlderLoadRow(OlderLoadStatus.Idle, canLoadOlder = false))
        assertTrue(shouldShowOlderLoadRow(OlderLoadStatus.Loading, canLoadOlder = true))
        assertTrue(shouldShowOlderLoadRow(OlderLoadStatus.Loading, canLoadOlder = false))
        assertTrue(shouldShowOlderLoadRow(OlderLoadStatus.Failed, canLoadOlder = true))
        assertFalse(shouldShowOlderLoadRow(OlderLoadStatus.Failed, canLoadOlder = false))
    }

    // ---- nextShouldAutoScroll ----

    private fun next(current: Boolean, isScrolling: Boolean, index: Int) =
        nextShouldAutoScroll(current, isScrolling, index)

    @Test
    fun nextShouldAutoScroll_scrollingIndex5_isTrue() {
        assertTrue(next(current = false, isScrolling = true, index = 5))
    }

    @Test
    fun nextShouldAutoScroll_scrollingIndex6_isFalse() {
        assertFalse(next(current = true, isScrolling = true, index = 6))
    }

    // 例如收起鍵盤後最新一則回到畫面上：沒有捲動，但已經在最新附近
    @Test
    fun nextShouldAutoScroll_notScrollingAtNewest_becomesTrue() {
        assertTrue(next(current = false, isScrolling = false, index = 0))
    }

    @Test
    fun nextShouldAutoScroll_notScrollingIndex5_becomesTrue() {
        assertTrue(next(current = false, isScrolling = false, index = 5))
    }

    @Test
    fun nextShouldAutoScroll_notScrollingIndex6_keepsCurrent() {
        assertTrue(next(current = true, isScrolling = false, index = 6))
        assertFalse(next(current = false, isScrolling = false, index = 6))
    }

    // 一次來很多則：使用者沒動手，index 一下子跳很遠
    @Test
    fun nextShouldAutoScroll_burstWhileNotScrolling_keepsTrue() {
        assertTrue(next(current = true, isScrolling = false, index = 30))
    }
}
