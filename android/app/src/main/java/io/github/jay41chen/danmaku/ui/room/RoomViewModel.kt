package io.github.jay41chen.danmaku.ui.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveCurrentUserUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock

// publicId 由導航的 key 傳入（assisted injection），其餘依賴由 Hilt 注入
@HiltViewModel(assistedFactory = RoomViewModel.Factory::class)
class RoomViewModel @AssistedInject constructor(
    @Assisted private val publicId: String,
    private val getRoom: GetRoomUseCase,
    private val observeRoomMessages: ObserveRoomMessagesUseCase,
    private val sendMessage: SendMessageUseCase,
    private val observeCurrentUser: ObserveCurrentUserUseCase,
    // 進佇列時蓋時間戳用（TimeModule 提供；test 換成固定的 Clock）
    private val clock: Clock,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(publicId: String): RoomViewModel
    }

    // 每按一次有效的重試就 +1，內容用 flatMapLatest 跟著它重新載入
    private val retryTrigger = MutableStateFlow(0)

    // 整個畫面的唯一狀態來源：只經 dispatch → reduceRoom 改，不直接寫
    private val _state = MutableStateFlow(RoomUiState())

    // 官方建議：developer.android.com 的 state production 頁，「When possible, initialize the state production pipeline lazily」；不在 init 啟動非同步工作
    /**
     * 畫面狀態：RoomRoute 收集它。內容、目前使用者的更新都轉成 RoomMsg 進 dispatch。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<RoomUiState> = channelFlow {
        launch {
            retryTrigger.flatMapLatest { loadContent() }
                .collect { dispatch(RoomMsg.ContentChanged(it)) }
        }
        launch {
            observeCurrentUser.run().collect { dispatch(RoomMsg.UserChanged(it)) }
        }
        _state.collect { send(it) }
    }
        .stateIn(viewModelScope, SharingStarted.Lazily, RoomUiState())

    /**
     * 使用者在錯誤畫面按重試時呼叫。
     */
    fun retry() {
        dispatch(RoomMsg.RetryRequested)
    }

    /**
     * 輸入框文字改變時呼叫。
     *
     * @param text 輸入框目前的完整文字。
     */
    fun onInputChange(text: String) {
        dispatch(RoomMsg.InputChanged(text))
    }

    /**
     * 使用者按送出（或鍵盤的送出鍵）時呼叫；條件不符就什麼都不做。
     */
    fun send() {
        dispatch(RoomMsg.SendRequested)
    }

    /**
     * 把一個事件交給 reduceRoom 算出新狀態，並執行它要求的命令。
     *
     * @param msg 收到的事件。
     */
    private fun dispatch(msg: RoomMsg) {
        var pendingCommands = emptyList<RoomCommand>()
        // 在 update 裡用 it 算：讀、算、寫是同一個原子步驟，中間插進來的 dispatch 不會被蓋掉
        _state.update {
            val result = reduceRoom(it, msg)
            // 用 = 不用 +=：compareAndSet 失敗會重跑 lambda，只留最後（成功）那次的 commands
            pendingCommands = result.commands
            result.state
        }
        // 命令在 update 之外執行，副作用只會跑一次
        for (command in pendingCommands) {
            when (command) {
                is RoomCommand.SendMessage -> viewModelScope.launch {
                    val result = sendMessage.run(publicId = publicId, content = command.content)
                    dispatch(RoomMsg.SendFinished(result)) // 結果也走 reducer 回到迴圈
                }

                RoomCommand.Reload -> retryTrigger.update { it + 1 }
            }
        }
    }

    /**
     * 目前時間，給彈幕帶判斷佇列項目是否過期；和入列時間同一個 Clock。
     *
     * @return 目前時間（epoch ms）。
     */
    fun nowMillis(): Long = clock.millis()

    /**
     * 舞台已經處理完一則等著飛的訊息時呼叫（飛出去了或被丟掉都算）。
     *
     * @param id 處理完的訊息 id；佇列裡沒有這個 id 就什麼都不做。
     */
    fun onLaunched(id: Long) {
        // 彈幕帶發射（或因軌道全滿丟掉）後回報，從佇列拿掉；狀態佇列＋回報是官方「events 轉成 UI state」做法，
        // 轉螢幕時沒發射的還在佇列裡
        dispatch(RoomMsg.Launched(id))
    }

    private fun loadContent(): Flow<RoomContent> =
        combine(
            flow { emit(getRoom.run(publicId)) },
            // 放在 combine 之前：combine 在房間資料回來前只留最新一次 emission，放後面會漏掉中間的 Launch
            flow2 = observeRoomMessages.run(publicId)
                .onEach { result ->
                    // effects 是 List，整包一次交給 reducer（它會逐個處理）
                    if (result is RoomMessagesResult.Success && result.effects.isNotEmpty()) {
                        dispatch(RoomMsg.DanmakuEffects(result.effects, clock.millis()))
                    }
                },
            transform = ::toRoomContent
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
