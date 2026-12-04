package io.github.jay41chen.danmaku.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.usecase.GetCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePopularRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val getCurrentUser: GetCurrentUserUseCase,
    private val logoutUseCase: LogoutUseCase,
    private val observeRooms: ObserveRoomsUseCase,
    private val observePopularRooms: ObservePopularRoomsUseCase,
) : ViewModel() {
    private var runningJob: Job? = null
    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    val rooms: Flow<PagingData<Room>> = observeRooms.run().cachedIn(viewModelScope)

    val popularRooms: StateFlow<PopularRoomsUiState> = observePopularRooms.run()
        .mapNotNull { apiResult ->
            when (apiResult) {
                // 因為希望失敗時可以保留上一次成功的state，所以failure就傳null
                is ApiResult.Failure -> {
                    null
                }

                is ApiResult.Success -> {
                    val rooms = apiResult.value
                    PopularRoomsUiState.Loaded(rooms)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), PopularRoomsUiState.Hidden)

    init {
        loadUser()
    }

    fun retry() {
        loadUser()
    }

    fun logout() {
        viewModelScope.launch {
            logoutUseCase.run()
        }
    }

    private fun loadUser() {
        if (runningJob?.isActive == true) {
            return
        }
        _uiState.value = HomeUiState.Loading
        runningJob =
            viewModelScope.launch {
                when (val result = getCurrentUser.run()) {
                    is ApiResult.Failure -> _uiState.value = HomeUiState.Error
                    is ApiResult.Success -> _uiState.value =
                        HomeUiState.Loaded(user = result.value)
                }
            }
    }
}
