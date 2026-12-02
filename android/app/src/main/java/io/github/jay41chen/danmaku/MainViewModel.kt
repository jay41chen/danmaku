package io.github.jay41chen.danmaku

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.usecase.ObserveLoggedInUseCase
import io.github.jay41chen.danmaku.ui.session.SessionState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    observeLoggedIn: ObserveLoggedInUseCase,
) : ViewModel() {
    val session: StateFlow<SessionState> =
        observeLoggedIn.run().map { stateMapper(it) }
            .stateIn(
                scope = viewModelScope,
                initialValue = SessionState
                    .Loading,
                started = SharingStarted.Lazily,
            )

    private fun stateMapper(isLoggedIn: Boolean): SessionState {
        return if (isLoggedIn) SessionState.LoggedIn else SessionState.LoggedOut
    }
}
