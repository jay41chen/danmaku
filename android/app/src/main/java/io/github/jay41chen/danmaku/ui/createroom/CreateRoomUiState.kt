package io.github.jay41chen.danmaku.ui.createroom

import io.github.jay41chen.danmaku.domain.model.CreateRoomResult

data class CreateRoomUiState(
    val name: String = "",
    val status: SubmitStatus = SubmitStatus.Idle,
) {
    val buttonEnabled: Boolean
        get() = name.isNotBlank() && (status is SubmitStatus.Idle || status is SubmitStatus.Failed)
    val inputEnabled: Boolean
        get() = status !is SubmitStatus.Submitting
}

sealed interface SubmitStatus {
    data object Idle : SubmitStatus
    data object Submitting : SubmitStatus
    data class Failed(val error: CreateRoomResult.Failure) : SubmitStatus

    data class Created(val publicId: String) : SubmitStatus
}
