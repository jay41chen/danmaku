package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.domain.model.LoginResult

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val isSubmitting: Boolean = false,
    val error: LoginResult.Failure? = null,
    // 這次登入請求成功了（一次性旗標，不是「有沒有人登入」）；Route 看到 true 就通知導航，Login 頁隨後被 pop，所以不需要重設
    val loginSucceeded: Boolean = false,
) {
    val buttonEnabled: Boolean
        get() = !isSubmitting && username.isNotBlank() && password.isNotBlank()
}