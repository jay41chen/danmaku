package io.github.jay41chen.danmaku.ui.wake

sealed interface WakeGateState {
    // showText = false 是前 1 秒的安靜期：server 是醒的就不會閃一下文字
    data class Checking(val showText: Boolean) : WakeGateState
    data object Failed : WakeGateState
    data object Ready : WakeGateState
}
