package io.github.jay41chen.danmaku.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.usecase.GetCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val getCurrentUser: GetCurrentUserUseCase,
    private val logoutUseCase: LogoutUseCase,
) : ViewModel() {
    private var runningJob: Job? = null
    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    init {
        loadUser()
    }

    fun retry() {
        loadUser()
    }

    fun logout() {
        viewModelScope.launch {
            logoutUseCase.run()
        }
    }

    private fun loadUser() {
        if (runningJob?.isActive == true) {
            return
        }
        _uiState.value = HomeUiState.Loading
        runningJob?.cancel()
        runningJob =
            viewModelScope.launch {
                when (val result = getCurrentUser.run()) {
                    is ApiResult.Failure -> _uiState.value = HomeUiState.Error
                    is ApiResult.Success -> _uiState.value =
                        HomeUiState.Loaded(user = result.value)
                }
            }
    }
}
