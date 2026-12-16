package io.github.jay41chen.danmaku.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.usecase.LoginUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LoginViewModel @Inject constructor(private val loginUseCase: LoginUseCase) : ViewModel() {
    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    fun onUsernameChange(name: String) {
        _uiState.update { it.copy(username = name) }
    }

    fun onPasswordChange(pw: String) {
        _uiState.update { it.copy(password = pw) }
    }

    fun onLogin() {
        // 按鈕不能按的狀態（載入中、欄位空白）就不送；IME Done 也走這裡
        if (!uiState.value.buttonEnabled) {
            return
        }
        _uiState.update { it.copy(isSubmitting = true, error = null) }

        val snapshot = uiState.value

        viewModelScope.launch {
            try {
                when (val result = loginUseCase.run(snapshot.username, snapshot.password)) {
                    // 標記成功；LoginRoute 觀察到後送 LoginSucceeded 給導航
                    is LoginResult.Success -> _uiState.update { it.copy(loginSucceeded = true) }

                    is LoginResult.Failure ->
                        _uiState.update { it.copy(error = result) }
                }
            } finally {
                _uiState.update { it.copy(isSubmitting = false) }
            }
        }
    }
}