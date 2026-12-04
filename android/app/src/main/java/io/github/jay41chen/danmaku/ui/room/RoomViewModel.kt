package io.github.jay41chen.danmaku.ui.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// publicId 由導航的 key 傳入（assisted injection），其餘依賴由 Hilt 注入
@HiltViewModel(assistedFactory = RoomViewModel.Factory::class)
class RoomViewModel @AssistedInject constructor(
    @Assisted private val publicId: String,
    private val getRoom: GetRoomUseCase,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(publicId: String): RoomViewModel
    }

    private var loadingJob: Job? = null
    private val _uiState = MutableStateFlow<RoomUiState>(RoomUiState.Loading)
    val uiState: StateFlow<RoomUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    // 使用者在錯誤畫面按重試
    fun retry() {
        load()
    }

    // 依 publicId 載入房間並更新 uiState
    private fun load() {
        if (loadingJob?.isActive == true) {
            return
        }

        loadingJob = viewModelScope.launch {
            _uiState.value = RoomUiState.Loading
            _uiState.value = when (val result = getRoom.run(publicId)) {
                is RoomResult.Failure -> RoomUiState.Error
                RoomResult.NotFound -> RoomUiState.NotFound
                is RoomResult.Success -> RoomUiState.Loaded(result.detail)
            }
        }
    }
}
