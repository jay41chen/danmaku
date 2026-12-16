package io.github.jay41chen.danmaku.data.remote.realtime

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.jay41chen.danmaku.domain.repository.AppForegroundRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

// app 現在是不是在前景；RealtimeManager 只在前景時開著連線。測試換成假的，不用碰 ProcessLifecycleOwner
// 繼承 domain 的 AppForegroundRepository：同一個實作同時給 RealtimeManager 和 app 層（WakeGate）用，不另寫一份 delegate
internal interface AppForegroundSource : AppForegroundRepository

internal class ProcessLifecycleForegroundSource @Inject constructor() : AppForegroundSource {
    // ProcessLifecycleOwner 把所有 Activity 的狀態合成一個：換畫面、轉螢幕時不會閃一下「背景」
    // distinctUntilChanged：STARTED 以上的狀態（STARTED → RESUMED）變動不算前景有變
    override val isForeground: Flow<Boolean> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
        .map { it.isAtLeast(Lifecycle.State.STARTED) }
        .distinctUntilChanged()
}
