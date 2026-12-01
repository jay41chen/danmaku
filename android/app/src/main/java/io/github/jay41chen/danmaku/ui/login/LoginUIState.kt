package io.github.jay41chen.danmaku.ui.login

import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.model.User

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val isLoading: Boolean = false,
    val error: LoginResult.Failure? = null,
    val loggedInUser: User? = null,
) {
    val buttonEnabled: Boolean
        get() = !isLoading && username.isNotBlank() && password.isNotBlank()
}