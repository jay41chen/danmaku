package io.github.jay41chen.danmaku.ui.createroom

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.CreateRoomResult
import io.github.jay41chen.danmaku.domain.usecase.CreateRoomUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CreateRoomViewModel @Inject constructor(
    private val createRoom: CreateRoomUseCase,
) : ViewModel() {
    private val _uiState = MutableStateFlow(CreateRoomUiState())
    val uiState: StateFlow<CreateRoomUiState> = _uiState.asStateFlow()

    /** 建立房間頁唯一的輸入入口。 */
    fun onIntent(intent: CreateRoomIntent) {
        when (intent) {
            is CreateRoomIntent.NameChanged -> onNameChange(intent.name)
            CreateRoomIntent.SubmitClicked -> onSubmit()
        }
    }

    private fun onNameChange(name: String) {
        if (!uiState.value.inputEnabled) {
            return
        }
        _uiState.update {
            // 只有 Failed 打字後改回 Idle；when 不寫 else，之後新增狀態時 compiler 會要求在這裡決定
            val status = when (val current = it.status) {
                is SubmitStatus.Failed -> SubmitStatus.Idle
                SubmitStatus.Idle, SubmitStatus.Submitting, is SubmitStatus.Created -> current
            }
            it.copy(name = name, status = status)
        }
    }

    private fun onSubmit() {
        if (!uiState.value.buttonEnabled) {
            return
        }
        _uiState.update { it.copy(status = SubmitStatus.Submitting) }
        viewModelScope.launch {
            val name = uiState.value.name
            when (val result = createRoom.execute(name)) {
                is CreateRoomResult.Failure -> _uiState.update {
                    it.copy(status = SubmitStatus.Failed(error = result))
                }

                is CreateRoomResult.Success -> _uiState.update {
                    it.copy(
                        status = SubmitStatus.Created(
                            result.room.publicId
                        )
                    )
                }
            }
        }
    }
}
