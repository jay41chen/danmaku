package io.github.jay41chen.danmaku.ui.wake

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.usecase.WakeServerUseCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

// 前 1 秒不顯示任何東西，server 是醒的就不會閃一下
private const val QUIET_MILLIS = 1_000L

// 首次連線閘門（first-connection gate），和 web 的 WakeGate.tsx 對應：確認 server 連得到之後才讓 App 往下走。
// 這是通用的：server 真的掛了（付費主機也一樣）也會顯示「伺服器沒有回應」。
// 只有標 [免費方案] 的部分（文案、deadline 的數字）跟免費主機冷啟動綁在一起，之後要移除就找這個標記。
// 一旦 Ready 就不再檢查（和 web 一樣）。
@HiltViewModel
class WakeGateViewModel @Inject constructor(
    private val wakeServer: WakeServerUseCase,
) : ViewModel() {
    private val _state = MutableStateFlow<WakeGateState>(WakeGateState.Checking(showText = false))
    val state: StateFlow<WakeGateState> = _state.asStateFlow()

    init {
        check(quietMillis = QUIET_MILLIS)
    }

    // 只有失敗畫面有重試鈕；其他狀態下忽略，避免同時跑兩輪
    fun retry() {
        if (_state.value !is WakeGateState.Failed) return
        check(quietMillis = 0L)
    }

    // quietMillis = 0（重試）：使用者剛按了按鈕，要立刻看到「喚醒中」，不再靜默
    private fun check(quietMillis: Long) {
        _state.value = WakeGateState.Checking(showText = quietMillis == 0L)
        viewModelScope.launch {
            val quiet = launch {
                delay(quietMillis)
                _state.update { if (it is WakeGateState.Checking) WakeGateState.Checking(true) else it }
            }
            val ok = wakeServer.run()
            // 計時器 lambda 裡的 `if (it is Checking)` 守衛才是保證晚到的計時器不會蓋掉 Ready / Failed 的關鍵；
            // cancel() 只是讓計時器不用再白等
            quiet.cancel()
            _state.value = if (ok) WakeGateState.Ready else WakeGateState.Failed
        }
    }
}
