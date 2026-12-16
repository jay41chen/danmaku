package io.github.jay41chen.danmaku.ui.wake

/**
 * 首次連線閘門的 UI 狀態：MainActivity 只讀下面兩個 getter 來決定閘門怎麼顯示。
 *
 * @property gate 目前檢查狀態。
 * @property gateOpenedOnce 閘門打開過至少一次（曾經 Ready）；之後不會變回 false。放在 ViewModel 才能撐過旋轉。
 *   和 [gate] 放在同一個 state，兩者永遠在同一次更新裡一起變。
 */
data class WakeGateUiState(
    val gate: WakeGateState,
    val gateOpenedOnce: Boolean,
) {
    /** 閘門取代整個內容（NavHost 不組合）。 */
    val replacesContent: Boolean
        get() {
            // 只看 gateOpenedOnce：gate 和它在同一次 update 裡一起改，不會出現「Ready 但還沒開過」，所以不用再排除 Ready
            return !gateOpenedOnce
        }

    /** 閘門蓋在已組合的內容上。 */
    val showsOverlay: Boolean
        get() {
            val (gate, gateOpenedOnce) = this.gate to this.gateOpenedOnce
            // 每個分支都要求 gateOpenedOnce：還沒開過時是 replacesContent 負責（取代內容），兩者不能同時為 true
            return when (gate) {
                // 靜默期（showText = false）不蓋：server 醒著時完全無感
                is WakeGateState.Checking -> gate.showText && gateOpenedOnce
                WakeGateState.Failed -> gateOpenedOnce
                // 已經 Ready：內容正常顯示，不蓋
                WakeGateState.Ready -> false
            }
        }
}
