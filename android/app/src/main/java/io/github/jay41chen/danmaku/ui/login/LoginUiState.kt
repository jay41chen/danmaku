package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.domain.model.LoginResult

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val isSubmitting: Boolean = false,
    val error: LoginError? = null,
    // 正在等 captcha 的那次登入；null = 沒有在等
    val loginAwaitingCaptcha: LoginAwaitingCaptcha? = null,
    // 這次登入請求成功了（一次性旗標，不是「有沒有人登入」）；Route 看到 true 就通知導航，Login 頁隨後被 pop，所以不需要重設
    val loginSucceeded: Boolean = false,
) {
    val buttonEnabled: Boolean
        get() = !isSubmitting && loginAwaitingCaptcha == null && username.isNotBlank() && password.isNotBlank()

    // 不印密碼，避免跟著 log 或錯誤訊息流出去
    override fun toString(): String =
        "LoginUiState(username=$username, password=***, isSubmitting=$isSubmitting, error=$error, " +
            "loginAwaitingCaptcha=$loginAwaitingCaptcha, loginSucceeded=$loginSucceeded)"
}

// 正在等 captcha 的登入：拿到 token 後用這組帳密重送
data class LoginAwaitingCaptcha(val siteKey: String, val username: String, val password: String) {
    // 不印密碼，避免跟著 log 或錯誤訊息流出去
    override fun toString(): String = "LoginAwaitingCaptcha(siteKey=$siteKey, username=$username, password=***)"
}

// 登入頁要顯示的錯誤
sealed interface LoginError {
    // server（或網路）回的登入失敗
    data class LoginFailed(val failure: LoginResult.Failure) : LoginError

    // captcha 做完重送，server 還是要求 captcha
    data object CaptchaRejected : LoginError

    // captcha 元件沒辦法完成驗證
    data object CaptchaUnavailable : LoginError
}
