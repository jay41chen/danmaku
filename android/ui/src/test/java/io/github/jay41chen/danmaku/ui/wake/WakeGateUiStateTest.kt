package io.github.jay41chen.danmaku.ui.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeGateUiStateTest {
    private fun ui(gate: WakeGateState, gateOpenedOnce: Boolean) = WakeGateUiState(gate, gateOpenedOnce)

    @Test
    fun replacesContent_checkingQuietNeverReady_true() {
        assertTrue(ui(WakeGateState.Checking(false), false).replacesContent)
    }

    @Test
    fun replacesContent_failedNeverReady_true() {
        assertTrue(ui(WakeGateState.Failed, false).replacesContent)
    }

    @Test
    fun replacesContent_readyAfterReady_false() {
        assertFalse(ui(WakeGateState.Ready, true).replacesContent)
    }

    @Test
    fun replacesContent_checkingWithTextAfterReady_false() {
        assertFalse(ui(WakeGateState.Checking(true), true).replacesContent)
    }

    @Test
    fun showsOverlay_checkingWithTextAfterReady_true() {
        assertTrue(ui(WakeGateState.Checking(true), true).showsOverlay)
    }

    @Test
    fun showsOverlay_failedAfterReady_true() {
        assertTrue(ui(WakeGateState.Failed, true).showsOverlay)
    }

    // 靜默期：server 醒著就完全無感
    @Test
    fun showsOverlay_checkingQuietAfterReady_false() {
        assertFalse(ui(WakeGateState.Checking(false), true).showsOverlay)
    }

    @Test
    fun showsOverlay_readyAfterReady_false() {
        assertFalse(ui(WakeGateState.Ready, true).showsOverlay)
    }

    // 還沒 Ready 過時是「取代」，不是「蓋」
    @Test
    fun showsOverlay_failedNeverReady_false() {
        assertFalse(ui(WakeGateState.Failed, false).showsOverlay)
    }

    // 所有合法組合：取代和蓋上去不會同時為 true（(Ready, false) 不會發生，不列入）
    @Test
    fun replacesContent_and_showsOverlay_neverBothTrue() {
        val gates = listOf(WakeGateState.Checking(false), WakeGateState.Checking(true), WakeGateState.Failed)
        val states = gates.flatMap { g -> listOf(false, true).map { ui(g, it) } } + ui(WakeGateState.Ready, true)
        for (s in states) {
            assertFalse("$s", s.replacesContent && s.showsOverlay)
        }
    }
}
