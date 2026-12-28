package io.github.jay41chen.danmaku.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.AccountState
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.usecase.LogoutUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountStateUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePopularRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomsUseCase
import io.github.jay41chen.danmaku.domain.usecase.SwitchAccountUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val observeAccountState: ObserveAccountStateUseCase,
    private val logoutUseCase: LogoutUseCase,
    private val observeRooms: ObserveRoomsUseCase,
    private val observePopularRooms: ObservePopularRoomsUseCase,
    private val observeAccounts: ObserveAccountsUseCase,
    private val switchAccountUseCase: SwitchAccountUseCase,
) : ViewModel() {
    val rooms: Flow<PagingData<Room>> = observeRooms.execute().cachedIn(viewModelScope)

    val popularRooms: StateFlow<PopularRoomsUiState> = observePopularRooms.execute()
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
    val uiState: StateFlow<HomeUiState> = combine(observeAccountState.execute(), observeAccounts.execute()) { accountState, accounts ->
        when (accountState) {
            AccountState.Guest -> HomeUiState.Guest
            is AccountState.LoggedIn -> HomeUiState.Loaded(user = accountState.user, accounts = accounts)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Lazily,
        initialValue = HomeUiState.Loading,
    )

    fun logout() {
        viewModelScope.launch { logoutUseCase.execute() }
    }

    // 切換使用中的帳號；current user 的 Flow 會跟著變，畫面自動更新
    fun switchAccount(userId: Long) {
        viewModelScope.launch { switchAccountUseCase.execute(userId) }
    }
}
