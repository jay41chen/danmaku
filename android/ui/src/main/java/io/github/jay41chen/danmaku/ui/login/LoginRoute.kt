package io.github.jay41chen.danmaku.ui.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jay41chen.danmaku.ui.R
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.ui.login.captcha.LoginCaptcha
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

@Composable
fun LoginRoute(
    onBack: () -> Unit,
    onLoginSucceeded: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // UI events as state：成功旗標變 true 時通知導航一次
    LaunchedEffect(state.loginSucceeded) { if (state.loginSucceeded) onLoginSucceeded() }
    LoginScreen(
        modifier = modifier,
        state = state,
        onIntent = viewModel::onIntent,
        onBack = onBack,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    state: LoginUiState,
    onIntent: (LoginIntent) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.room_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OutlinedTextField(
            value = state.username,
            onValueChange = { onIntent(LoginIntent.UsernameChanged(it)) },
            label = { Text(stringResource(R.string.login_username_label)) },
            singleLine = true,
            // 等 captcha 時送出的是按下登入那一刻的帳密，改了也沒用
            enabled = state.loginAwaitingCaptcha == null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        // 和密碼欄包在一起：captcha 閒置時高度是 0，直接放外層會被 spacedBy 多留一格空白
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            OutlinedTextField(
                value = state.password,
                onValueChange = { onIntent(LoginIntent.PasswordChanged(it)) },
                label = { Text(stringResource(R.string.login_password_label)) },
                singleLine = true,
                enabled = state.loginAwaitingCaptcha == null,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (state.buttonEnabled) {
                        keyboardController?.hide()
                        onIntent(LoginIntent.LoginClicked)
                    }
                }),
                supportingText = {
                    state.error?.let { error ->
                        Text(
                            text = error.toMessage(),
                            modifier = Modifier.fillMaxWidth(),   // 撐滿輸入框寬度，靠右才有空間可靠
                            textAlign = TextAlign.End,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            )
            LoginCaptcha(
                siteKey = state.loginAwaitingCaptcha?.siteKey,
                onIntent = onIntent,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Button(
            onClick = { onIntent(LoginIntent.LoginClicked) },
            enabled = state.buttonEnabled,
        ) {
            if (state.isSubmitting) CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp
            )
            else Text(stringResource(R.string.login_button))
        }
    }
    }
}

@Preview(showBackground = true)
@Composable
private fun LoginScreenPreview() {
    DanmakuTheme {
        LoginScreen(
            state = LoginUiState(),
            onIntent = {},
            onBack = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun LoginScreenLoadingPreview() {
    DanmakuTheme {
        LoginScreen(
            state = LoginUiState(username = "jay", password = "x", isSubmitting = true),
            onIntent = {},
            onBack = {},
        )
    }
}

// 把畫面上的錯誤翻成給使用者看的文字；when 窮舉，新增 LoginError 時 compiler 會提醒
@Composable
private fun LoginError.toMessage(): String = when (this) {
    is LoginError.LoginFailed -> failure.toMessage()
    LoginError.CaptchaRejected -> stringResource(R.string.login_error_captcha_rejected)
    LoginError.CaptchaUnavailable -> stringResource(R.string.login_error_captcha_unavailable)
}

// 把 domain 的失敗類型翻成給使用者看的文字；when 窮舉，新增 Failure 時 compiler 會提醒
@Composable
private fun LoginResult.Failure.toMessage(): String = when (this) {
    LoginResult.InvalidCredentials -> stringResource(R.string.login_error_invalid_credentials)
    is LoginResult.RateLimited -> stringResource(R.string.login_error_rate_limited, retryAfterSeconds)
    LoginResult.Unavailable -> stringResource(R.string.login_error_unavailable)
    LoginResult.NetworkError -> stringResource(R.string.login_error_network)
    is LoginResult.Other -> stringResource(R.string.login_error_other)
}

@Preview(showBackground = true)
@Composable
private fun LoginScreenCaptchaPreview() {
    DanmakuTheme {
        LoginScreen(
            state = LoginUiState(
                username = "jay",
                password = "x",
                loginAwaitingCaptcha = LoginAwaitingCaptcha(siteKey = "preview", username = "jay", password = "x"),
            ),
            onIntent = {},
            onBack = {},
        )
    }
}
