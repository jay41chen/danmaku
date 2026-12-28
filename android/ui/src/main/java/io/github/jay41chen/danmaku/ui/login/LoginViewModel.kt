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

    /** 登入頁唯一的輸入入口。 */
    fun onIntent(intent: LoginIntent) {
        when (intent) {
            is LoginIntent.UsernameChanged -> _uiState.update { it.copy(username = intent.username) }
            is LoginIntent.PasswordChanged -> _uiState.update { it.copy(password = intent.password) }
            LoginIntent.LoginClicked -> login()
            is LoginIntent.CaptchaTokenReceived -> loginWithCaptchaToken(intent.token)
            LoginIntent.CaptchaFailed -> showCaptchaUnavailable()
            LoginIntent.CaptchaCancelled -> cancelCaptcha()
        }
    }

    private fun login() {
        val state = uiState.value
        // 按鈕不能按的狀態（載入中、欄位空白）就不送；IME Done 也走這裡
        if (!state.buttonEnabled) {
            return
        }
        submitLogin(state.username, state.password, captchaToken = null)
    }

    /**
     * captcha 通過後，帶著 [token] 把正在等 captcha 的那次登入重送一次。
     *
     * @param token Turnstile 給的一次性 captcha token。
     */
    private fun loginWithCaptchaToken(token: String) {
        val loginAwaitingCaptcha = _uiState.value.loginAwaitingCaptcha ?: return
        submitLogin(loginAwaitingCaptcha.username, loginAwaitingCaptcha.password, captchaToken = token)
    }

    /**
     * 送出一次登入並處理結果。
     * [username] 和 [password] 是按下登入那一刻的值，因為等待期間輸入框可能被改。
     *
     * @param captchaToken captcha 通過後重送時帶的 token；第一次送出是 null。
     */
    private fun submitLogin(username: String, password: String, captchaToken: String?) {
        _uiState.update {
            it.copy(
                loginAwaitingCaptcha = null, // 送出前就清掉，第二個 token 進來才會被忽略
                isSubmitting = true,
                error = null,
            )
        }
        viewModelScope.launch {
            try {
                when (val result = loginUseCase.execute(username, password, captchaToken)) {
                    // 標記成功；LoginRoute 觀察到後送 LoginSucceeded 給導航
                    is LoginResult.Success -> _uiState.update { it.copy(loginSucceeded = true) }

                    is LoginResult.Failure ->
                        _uiState.update { it.copy(error = LoginError.LoginFailed(result)) }

                    is LoginResult.CaptchaRequired ->
                        if (captchaToken == null) {
                            _uiState.update {
                                it.copy(
                                    loginAwaitingCaptcha = LoginAwaitingCaptcha(result.siteKey, username, password),
                                )
                            }
                        } else {
                            // 不再要一次 captcha，否則可能一直循環
                            _uiState.update { it.copy(error = LoginError.CaptchaRejected) }
                        }
                }
            } finally {
                _uiState.update { it.copy(isSubmitting = false) }
            }
        }
    }

    /** captcha 沒辦法完成（元件載入失敗或回報錯誤）：放棄正在等的登入並顯示錯誤。 */
    private fun showCaptchaUnavailable() {
        // 使用者取消之後，元件的錯誤仍可能晚到
        if (uiState.value.loginAwaitingCaptcha == null) {
            return
        }
        _uiState.update {
            it.copy(
                loginAwaitingCaptcha = null,
                error = LoginError.CaptchaUnavailable,
            )
        }
    }

    /** 使用者關掉 captcha：放棄正在等的登入，不顯示錯誤。 */
    private fun cancelCaptcha() {
        _uiState.update { it.copy(loginAwaitingCaptcha = null) }
    }
}
