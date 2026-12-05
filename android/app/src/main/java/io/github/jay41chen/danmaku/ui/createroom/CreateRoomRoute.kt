package io.github.jay41chen.danmaku.ui.createroom

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jay41chen.danmaku.R
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.ui.theme.DanmakuTheme

@Composable
fun CreateRoomRoute(
    onBack: () -> Unit,
    onCreated: (publicId: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: CreateRoomViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.status) {
        when (val status = state.status) {
            is SubmitStatus.Created -> onCreated(status.publicId)
            else -> Unit
        }
    }

    CreateRoomScreen(
        state = state,
        onNameChange = viewModel::onNameChange,
        onSubmit = viewModel::onSubmit,
        onBack = onBack,
        modifier = modifier,
    )
}

// 無狀態的畫面：名稱輸入框、建立按鈕（送出中顯示 progress）、錯誤訊息
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateRoomScreen(
    state: CreateRoomUiState,
    onNameChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val error = (state.status as? SubmitStatus.Failed)?.error
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.create_room_title)) },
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
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = state.name,
                onValueChange = onNameChange,
                label = { Text(stringResource(R.string.create_room_name_label)) },
                singleLine = true,
                // 規則在 CreateRoomUiState.inputEnabled：送出中不能改名稱，避免欄位顯示的名字跟送出的不一致
                enabled = state.inputEnabled,
                isError = error != null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(
                    text = stringResource(errorMessageRes(it)),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = onSubmit,
                enabled = state.buttonEnabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.status is SubmitStatus.Submitting) {
                    CircularProgressIndicator(modifier = Modifier.padding(2.dp))
                } else {
                    Text(stringResource(R.string.create_room_button))
                }
            }
        }
    }
}

// 把建立失敗的結果對應到錯誤字串；CreateRoomScreen 顯示在輸入框下方
private fun errorMessageRes(error: CreateRoomResult.Error): Int = when (error) {
    is CreateRoomResult.InvalidName -> when (error.code) {
        "room_name_length" -> R.string.create_room_error_length
        "room_name_invalid" -> R.string.create_room_error_invalid
        "room_name_surrounding_space" -> R.string.create_room_error_surrounding_space
        "room_name_consecutive_spaces" -> R.string.create_room_error_consecutive_spaces
        "room_name_too_many_marks" -> R.string.create_room_error_too_many_marks
        else -> R.string.create_room_error_invalid
    }

    CreateRoomResult.LimitReached -> R.string.create_room_error_limit_reached
    is CreateRoomResult.Failure -> R.string.create_room_error_failure
}

@Preview(showBackground = true)
@Composable
private fun CreateRoomScreenEmptyPreview() {
    DanmakuTheme {
        CreateRoomScreen(state = CreateRoomUiState(), onNameChange = {}, onSubmit = {}, onBack = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun CreateRoomScreenErrorPreview() {
    DanmakuTheme {
        CreateRoomScreen(
            state = CreateRoomUiState(
                name = " 聊天室",
                status = SubmitStatus.Failed(CreateRoomResult.InvalidName("room_name_surrounding_space")),
            ),
            onNameChange = {},
            onSubmit = {},
            onBack = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun CreateRoomScreenFailurePreview() {
    DanmakuTheme {
        CreateRoomScreen(
            state = CreateRoomUiState(
                name = "聊天室",
                status = SubmitStatus.Failed(CreateRoomResult.Failure(ApiError.NetworkError)),
            ),
            onNameChange = {},
            onSubmit = {},
            onBack = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun CreateRoomScreenSubmittingPreview() {
    DanmakuTheme {
        CreateRoomScreen(
            state = CreateRoomUiState(name = "聊天室", status = SubmitStatus.Submitting),
            onNameChange = {},
            onSubmit = {},
            onBack = {},
        )
    }
}
