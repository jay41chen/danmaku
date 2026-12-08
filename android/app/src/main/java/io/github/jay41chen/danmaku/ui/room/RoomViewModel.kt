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
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// publicId 由導航的 key 傳入（assisted injection），其餘依賴由 Hilt 注入
@HiltViewModel(assistedFactory = RoomViewModel.Factory::class)
class RoomViewModel @AssistedInject constructor(
    @Assisted private val publicId: String,
    private val getRoom: GetRoomUseCase,
    private val observeRoomMessages: ObserveRoomMessagesUseCase,
    private val sendMessage: SendMessageUseCase,
    private val observeCurrentUser: ObserveCurrentUserUseCase,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(publicId: String): RoomViewModel
    }

    // 每按一次有效的重試就 +1，content 用 flatMapLatest 跟著它重新載入
    private val retryTrigger = MutableStateFlow(0)

    // 輸入框狀態，只有 ViewModel 寫；做判斷時讀這裡（讀寫同源，3.21）
    private data class RoomForm(
        val input: String = "",
        val isSending: Boolean = false,
        val sendError: SendMessageResult.Error? = null,
    )

    private val _form = MutableStateFlow(RoomForm())

    private var sendingJob: Job? = null

    /**
     * 房間內容的載入狀態：uiState 組合它和輸入框狀態；retry() 會讓它重新載入。
     * 沒有 collector 之前不會開始載入（Lazily），第一次有人 collect 才抓。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val content: StateFlow<RoomContent> =
        retryTrigger.flatMapLatest { loadContent() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Lazily,
                initialValue = RoomContent.Loading,
            )

    /**
     * 畫面狀態：RoomRoute 收集它。content、輸入框狀態、目前使用者任一個變了就重算。
     */
    val uiState: StateFlow<RoomUiState> = combine(
        flow = content,
        flow2 = observeCurrentUser.run(),
        flow3 = _form,
    ) { content, user, form ->
        RoomUiState(
            content = content,
            input = form.input,
            isSending = form.isSending,
            sendError = form.sendError,
            availability = user.toAvailability(),
        )
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RoomUiState())

    // 目前使用者 → 能不能發言：已登入可送、訪客要先登入、讀取中或讀取失敗時暫時不能送
    private fun CurrentUser.toAvailability(): SendAvailability = when (this) {
        is CurrentUser.Loaded -> SendAvailability.Allowed
        CurrentUser.Guest -> SendAvailability.LoginRequired
        CurrentUser.Loading, is CurrentUser.Failed -> SendAvailability.Unavailable
    }

    /**
     * 使用者在錯誤畫面按重試時呼叫。
     */
    fun retry() {
        if (content.value !is RoomContent.Error) {
            return
        }
        retryTrigger.update { it + 1 }
    }

    /**
     * 輸入框文字改變時呼叫。
     *
     * @param text 輸入框目前的完整文字。
     */
    fun onInputChange(text: String) {
        _form.update {
            it.copy(input = text, sendError = null)
        }
    }

    /**
     * 使用者按送出（或鍵盤的送出鍵）時呼叫；條件不符就什麼都不做。
     */
    fun send() {
        if (sendingJob?.isActive == true) {
            return
        }
        // 用和送出按鈕同一套規則（RoomUiState.sendEnabled）判斷；讀 _form 而不是 uiState，剛寫入的 input 才看得到
        val form = _form.value
        val state = RoomUiState(
            content = content.value,
            input = form.input,
            isSending = form.isSending,
            sendError = form.sendError,
            availability = uiState.value.availability,
        )
        if (!state.sendEnabled) {
            return
        }
        // 送出通過檢查的那份內容，不在 launch 裡重讀
        val content = form.input
        sendingJob = viewModelScope.launch {
            // 再送一次時清掉上一次的錯誤，不然成功後紅字還留著
            _form.update { it.copy(isSending = true, sendError = null) }

            val result = sendMessage.run(
                publicId = publicId,
                content = content
            )
            when (result) {
                is SendMessageResult.Error -> {
                    _form.update {
                        it.copy(
                            isSending = false,
                            sendError = result,
                        )
                    }
                }

                is SendMessageResult.Success -> {
                    _form.update {
                        it.copy(
                            isSending = false,
                            input = "",
                        )
                    }
                }

            }
        }
    }

    private fun loadContent(): Flow<RoomContent> =
        combine(
            flow { emit(getRoom.run(publicId)) },
            observeRoomMessages.run(publicId),
            ::toRoomContent
        )
            .onStart { emit(RoomContent.Loading) }

    private fun toRoomContent(
        roomResult: RoomResult,
        messageResult: RoomMessagesResult
    ): RoomContent = when {
        roomResult is RoomResult.Success && messageResult is RoomMessagesResult.Success ->
            RoomContent.Loaded(
                detail = roomResult.detail,
                messages = messageResult.messages
            )

        // NotFound 先於 Error：只要有一邊確定房間不存在，重試也沒用，直接顯示找不到
        roomResult is RoomResult.NotFound || messageResult is RoomMessagesResult.NotFound ->
            RoomContent.NotFound

        else -> RoomContent.Error
    }
}
