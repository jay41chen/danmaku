package io.github.jay41chen.danmaku.ui.wake

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.usecase.ObserveAppForegroundUseCase
import io.github.jay41chen.danmaku.domain.usecase.WakeServerUseCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import javax.inject.Inject

// 前 1 秒不顯示任何東西，server 是醒的就不會閃一下
private const val QUIET_MILLIS = 1_000L

// [免費方案] 免費主機閒置約 15 分鐘就休眠；背景待滿 10 分鐘再回來時，server 很可能睡了，要重新檢查
private const val RECHECK_AFTER_BACKGROUND_MILLIS = 10 * 60 * 1000L

// 首次連線閘門（first-connection gate），和 web 的 WakeGate.tsx 對應：確認 server 連得到之後才讓 App 往下走。
// 這是通用的：server 真的掛了（付費主機也一樣）也會顯示「伺服器沒有回應」。
// 只有標 [免費方案] 的部分（文案、deadline 的數字、背景重檢）跟免費主機冷啟動綁在一起，之後要移除就找這個標記。
// Ready 之後只在「背景待滿 10 分鐘再回前景」時重檢一次；Checking / Failed 時回前景不處理。
@HiltViewModel
class WakeGateViewModel @Inject constructor(
    private val wakeServer: WakeServerUseCase,
    private val observeAppForeground: ObserveAppForegroundUseCase,
    // 用 wall-clock：手動改系統時間可能多觸發或漏掉一次重檢，可以接受
    private val clock: Clock,
) : ViewModel() {
    // gateOpenedOnce（是否曾經 Ready 過）放在 ViewModel 才能撐過旋轉；UI 用它決定閘門是「取代內容」還是「蓋在內容上」，避免重檢時把 NavHost 拆掉。
    // 和 gate 放同一個 state（一起改的位置見 check() 結尾）
    private val _state = MutableStateFlow(
        WakeGateUiState(gate = WakeGateState.Checking(showText = false), gateOpenedOnce = false),
    )

    // 不在 init 放非同步工作（官方 state production 建議）：第一次有人收集 state 才開始首次檢查。
    // SharingStarted.Lazily 啟動後永遠不會停止/重啟，所以 onStart 在每個 ViewModel 只會跑一次，
    // 不需要額外的 guard；收集者離開再回來（例如旋轉）也不會重複檢查。
    // 前景監聽也放在這裡，沿用同一個「只啟動一次」的保證
    val state: StateFlow<WakeGateUiState> = _state
        .onStart {
            check(quietMillis = QUIET_MILLIS)
            watchForeground()
        }
        .stateIn(
            viewModelScope,
            SharingStarted.Lazily,
            WakeGateUiState(gate = WakeGateState.Checking(showText = false), gateOpenedOnce = false),
        )

    /** 閘門畫面唯一的輸入入口。 */
    fun onIntent(intent: WakeGateIntent) {
        when (intent) {
            WakeGateIntent.RetryClicked -> retry()
        }
    }

    // 只有失敗畫面有重試鈕；其他狀態下忽略，避免同時跑兩輪
    private fun retry() {
        if (_state.value.gate !is WakeGateState.Failed) return
        check(quietMillis = 0L)
    }

    private fun watchForeground() {
        viewModelScope.launch {
            var backgroundedAtMillis: Long? = null
            observeAppForeground.execute().collect { foreground ->
                if (!foreground) {
                    backgroundedAtMillis = clock.millis()
                } else {
                    // 起始的 true 沒有背景時間可比（backgroundedAtMillis 是 null）→ 自然略過
                    val since = backgroundedAtMillis
                    backgroundedAtMillis = null
                    val longEnough = since != null && clock.millis() - since >= RECHECK_AFTER_BACKGROUND_MILLIS
                    // 只在 Ready 時重檢：Checking 已經在跑，Failed 有重試鈕，不能多開一輪
                    if (longEnough && _state.value.gate is WakeGateState.Ready) {
                        check(quietMillis = QUIET_MILLIS)
                    }
                }
            }
        }
    }

    // quietMillis = 0（重試）：使用者剛按了按鈕，要立刻看到「喚醒中」，不再靜默
    private fun check(quietMillis: Long) {
        _state.update { it.copy(gate = WakeGateState.Checking(showText = quietMillis == 0L)) }
        viewModelScope.launch {
            val quiet = launch {
                delay(quietMillis)
                _state.update {
                    if (it.gate is WakeGateState.Checking) it.copy(gate = WakeGateState.Checking(true)) else it
                }
            }
            val ok = wakeServer.execute()
            // 計時器 lambda 裡的 `if (it is Checking)` 守衛才是保證晚到的計時器不會蓋掉 Ready / Failed 的關鍵；
            // cancel() 只是讓計時器不用再白等
            quiet.cancel()
            // gate 和 gateOpenedOnce 一定要在同一次 update 裡改：WakeGateUiState.replacesContent 只看 gateOpenedOnce，拆成兩次可能讓畫面看到「Ready 但還沒開過」（unit test 抓不到，見 WakeGateViewModelTest）
            _state.update {
                it.copy(
                    gate = if (ok) WakeGateState.Ready else WakeGateState.Failed,
                    gateOpenedOnce = it.gateOpenedOnce || ok,
                )
            }
        }
    }
}
