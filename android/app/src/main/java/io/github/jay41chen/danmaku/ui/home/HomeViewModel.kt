package io.github.jay41chen.danmaku.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePopularRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.RetryCurrentUserUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val observeCurrentUser: ObserveCurrentUserUseCase,
    private val retryCurrentUser: RetryCurrentUserUseCase,
    private val logoutUseCase: LogoutUseCase,
    private val observeRooms: ObserveRoomsUseCase,
    private val observePopularRooms: ObservePopularRoomsUseCase,
) : ViewModel() {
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

    // Home 畫面的使用者區塊狀態；HomeRoute 訂閱
    val uiState: StateFlow<HomeUiState> = observeCurrentUser.run().map { user ->
        when (user) {
            is CurrentUser.Failed -> HomeUiState.Error
            CurrentUser.Guest -> HomeUiState.Guest
            is CurrentUser.Loaded -> HomeUiState.Loaded(user = user.user)
            CurrentUser.Loading -> HomeUiState.Loading
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Lazily,
        initialValue = HomeUiState.Loading,
    )

    // 轉發 retry 訊號；只有目前使用者是 Failed 時，repository 才會重新抓 /me
    fun retry() {
        retryCurrentUser.run()
    }

    fun logout() {
        viewModelScope.launch { logoutUseCase.run() }
    }
}
