package io.github.jay41chen.danmaku.ui.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.model.mergeMessages
import io.github.jay41chen.danmaku.domain.usecase.GetRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// publicId 由導航的 key 傳入（assisted injection），其餘依賴由 Hilt 注入
@HiltViewModel(assistedFactory = RoomViewModel.Factory::class)
class RoomViewModel @AssistedInject constructor(
    @Assisted private val publicId: String,
    private val getRoom: GetRoomUseCase,
    private val getRoomMessages: GetRoomMessagesUseCase,
    private val sendMessage: SendMessageUseCase,
    private val observeCurrentUser: ObserveCurrentUserUseCase,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(publicId: String): RoomViewModel
    }

    private var loadingJob: Job? = null
    private var sendingJob: Job? = null

    // 本地狀態：load 的結果、messages、input、isSending、sendError；availability 留預設值，不在這裡維護
    private val _uiState = MutableStateFlow<RoomUiState>(RoomUiState.Loading)

    // 畫面狀態的兩個來源：本地狀態（_uiState）和目前使用者；任一個變了就重算。
    // availability 由目前使用者推出，不存進 _uiState，所以永遠跟實際使用者一致
    val uiState: StateFlow<RoomUiState> =
        combine(_uiState, observeCurrentUser.run()) { state, user ->
            if (state is RoomUiState.Loaded) state.copy(availability = user.toAvailability()) else state
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RoomUiState.Loading)

    init {
        load()
    }

    // 目前使用者 → 能不能發言：已登入可送、訪客要先登入、讀取中或讀取失敗時暫時不能送
    private fun CurrentUser.toAvailability(): SendAvailability = when (this) {
        is CurrentUser.Loaded -> SendAvailability.Allowed
        CurrentUser.Guest -> SendAvailability.LoginRequired
        CurrentUser.Loading, is CurrentUser.Failed -> SendAvailability.Unavailable
    }

    // 使用者在錯誤畫面按重試；載入進行中時忽略（由 load 內的檢查擋掉）
    fun retry() {
        load()
    }

    // 載入房間與歷史訊息並更新 _uiState：
    //   - 載入進行中就直接 return（retry 不重複打）
    //   - 先設 Loading，然後「同時」取房間與歷史訊息
    //   - 任一個 NotFound → NotFound；否則任一個 Failure → Error
    //   - 兩個都 Success → Loaded(detail, mergeMessages(emptyList(), messages))
    //   - availability 不在這裡設：由上面的 combine 依 currentUser 算出（Loaded → Allowed、Guest → LoginRequired、
    //     Loading / Failed → Unavailable），currentUser 變動時會跟著更新，不會丟掉 messages 和使用者輸入
    private fun load() {
        if (loadingJob?.isActive == true) {
            return
        }
        loadingJob = viewModelScope.launch {
            _uiState.update { RoomUiState.Loading }
            coroutineScope {
                val roomDeferred = async { getRoom.run(publicId) }
                val messagesDeferred = async { getRoomMessages.run(publicId) }
                val roomResult = roomDeferred.await()
                val messagesResults = messagesDeferred.await()
                val state: RoomUiState
                (if (roomResult is RoomResult.Success && messagesResults is RoomMessagesResult.Success) {
                    RoomUiState.Loaded(
                        detail = roomResult.detail,
                        messages = mergeMessages(emptyList(), messagesResults.messages),
                    )
                } else if (roomResult is RoomResult.NotFound || messagesResults is RoomMessagesResult.NotFound) {
                    RoomUiState.NotFound
                } else {
                    RoomUiState.Error
                }).also { state = it }
                _uiState.update { state }
            }
        }
    }

    // 輸入框文字改變：更新 input，並清掉 sendError
    fun onInputChange(text: String) {
        _uiState.update { state ->
            if (state is RoomUiState.Loaded) {
                state.copy(input = text, sendError = null)
            } else {
                state
            }
        }
    }

    // 送出訊息：
    //   - 狀態與 input 從 _uiState 讀，availability 從 combine 出來的 uiState 讀
    //   - 狀態不是 Loaded 或 sendEnabled 為 false 就什麼都不做（所以送出中再按一次不會重複打）
    //   - isSending = true、sendError = null，用「原始」input（不 trim）呼叫 sendMessage.run(publicId, input)
    //   - Success → messages = mergeMessages(messages, listOf(msg))、input = ""、isSending = false
    //   - 任何 Error → sendError = 該 Error、input 保留、isSending = false
    //     （RoomNotFound 也只設 sendError，不把整頁切成 NotFound）
    fun send() {
        if (sendingJob?.isActive == true) return
        // 狀態與輸入內容讀本地的 _uiState：剛寫進去的值立刻看得到（combine 出來的 uiState 要等 dispatcher 跑過才更新）。
        // availability 只存在 combine 出來的 uiState 裡，從那裡取；它只會因登入 / 登出改變，慢一拍不影響
        val local = _uiState.value as? RoomUiState.Loaded ?: return
        val availability = (uiState.value as? RoomUiState.Loaded)?.availability ?: return
        if (!local.copy(availability = availability).sendEnabled) return
        val content = local.input // 原始 input，不 trim

        sendingJob = viewModelScope.launch {
            _uiState.update {
                if (it is RoomUiState.Loaded) it.copy(
                    isSending = true,
                    sendError = null
                ) else it
            }
            val result = sendMessage.run(publicId, content)
            _uiState.update { current ->
                if (current !is RoomUiState.Loaded) {
                    current
                } else {
                    when (result) {
                        is SendMessageResult.Success -> current.copy(
                            messages = mergeMessages(current.messages, listOf(result.message)),
                            input = "",
                            isSending = false,
                        )

                        is SendMessageResult.Error -> current.copy(
                            sendError = result,
                            isSending = false
                        )
                    }
                }
            }
        }
    }
}
