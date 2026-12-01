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
        if (uiState.value.isLoading) {
            return
        }
        _uiState.update { it.copy(isLoading = true, error = null) }

        val snapshot = uiState.value

        viewModelScope.launch {
            try {
                when (val result = loginUseCase.run(snapshot.username, snapshot.password)) {
                    is LoginResult.Success ->
                        _uiState.update { it.copy(loggedInUser = result.user) }

                    is LoginResult.Failure ->
                        _uiState.update { it.copy(error = result) }
                }
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }

    }
}