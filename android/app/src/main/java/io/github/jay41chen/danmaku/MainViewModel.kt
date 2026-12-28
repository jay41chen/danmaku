package io.github.jay41chen.danmaku

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.ExpiredLogin
import io.github.jay41chen.danmaku.domain.usecase.DismissExpiredLoginUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountStateUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveExpiredLoginUseCase
import io.github.jay41chen.danmaku.ui.session.SessionState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    observeAccountState: ObserveAccountStateUseCase,
    observeExpiredLogin: ObserveExpiredLoginUseCase,
    private val dismissExpiredLogin: DismissExpiredLoginUseCase,
) : ViewModel() {
    val session: StateFlow<SessionState> =
        observeAccountState.execute().map { stateMapper(it) }
            .stateIn(
                scope = viewModelScope,
                initialValue = SessionState
                    .Loading,
                started = SharingStarted.Lazily,
            )

    // 使用中帳號的登入過期提示；UI 顯示完呼叫 onExpiredLoginShown 才會清掉
    val expiredLogin: StateFlow<ExpiredLogin?> = observeExpiredLogin.execute()

    // UI 已經顯示完這個帳號的過期提示：把它清掉
    fun onExpiredLoginShown(userId: Long) {
        dismissExpiredLogin.execute(userId)
    }

    private fun stateMapper(accountState: AccountState): SessionState {
        return when (accountState) {
            AccountState.Guest -> SessionState.Guest
            is AccountState.LoggedIn -> SessionState.LoggedIn
        }
    }
}
