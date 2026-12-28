package io.github.jay41chen.danmaku.ui.login

// 登入頁送給 LoginViewModel 的事件；名字說「發生了什麼」，要做什麼由 ViewModel 決定
sealed interface LoginIntent {
    data class UsernameChanged(val username: String) : LoginIntent

    data class PasswordChanged(val password: String) : LoginIntent {
        // 不印密碼，避免跟著 log 或錯誤訊息流出去
        override fun toString(): String = "PasswordChanged(password=***)"
    }

    // 按了登入按鈕或 IME Done
    data object LoginClicked : LoginIntent

    // captcha 通過，拿到 token
    data class CaptchaTokenReceived(val token: String) : LoginIntent {
        // 不印 token，避免跟著 log 或錯誤訊息流出去
        override fun toString(): String = "CaptchaTokenReceived(token=***)"
    }

    // captcha 元件載入失敗或回報錯誤
    data object CaptchaFailed : LoginIntent

    // 使用者關掉 captcha
    data object CaptchaCancelled : LoginIntent
}
