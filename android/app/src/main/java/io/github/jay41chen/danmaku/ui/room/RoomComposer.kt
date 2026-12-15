package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.SendMessageResult

// 輸入區：依 availability 顯示輸入框 + 送出鈕、「登入後發言」或停用的輸入框；錯誤顯示在下方
@Composable
internal fun Composer(
    input: String,
    isSending: Boolean,
    sendError: SendMessageResult.Error?,
    availability: SendAvailability,
    sendEnabled: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onLoginClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        when (availability) {
            SendAvailability.LoginRequired -> {
                Button(onClick = onLoginClick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.room_login_to_send))
                }
            }

            SendAvailability.Allowed, SendAvailability.Unavailable -> {
                val allowed = availability == SendAvailability.Allowed
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = onInputChange,
                        modifier = Modifier.weight(1f),
                        enabled = allowed,
                        readOnly = isSending,
                        label = { Text(stringResource(R.string.room_input_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (sendEnabled) onSend()
                        }),
                    )
                    Button(onClick = onSend, enabled = sendEnabled) {
                        Text(stringResource(R.string.room_send))
                    }
                }
            }
        }
        sendError?.let { error ->
            Text(
                text = error.toMessage(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

// 把 domain 的發送失敗翻成給使用者看的文字；when 窮舉，新增 Error 時 compiler 會提醒
@Composable
private fun SendMessageResult.Error.toMessage(): String = when (this) {
    is SendMessageResult.InvalidContent -> when (code) {
        "content_empty" -> stringResource(R.string.room_send_error_empty)
        "content_too_long" -> stringResource(R.string.room_send_error_too_long)
        "content_invalid" -> stringResource(R.string.room_send_error_invalid)
        else -> stringResource(R.string.room_send_error_content_other)
    }

    is SendMessageResult.RateLimited -> stringResource(
        R.string.room_send_error_rate_limited,
        retryAfterSeconds
    )

    SendMessageResult.RoomNotFound -> stringResource(R.string.room_not_found)
    is SendMessageResult.Failure -> when (error) {
        ApiError.Unauthorized -> stringResource(R.string.room_send_error_unauthorized)
        ApiError.NetworkError -> stringResource(R.string.room_send_error_network)
        else -> stringResource(R.string.room_send_error_failure)
    }
}
