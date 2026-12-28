package io.github.jay41chen.danmaku.ui.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.model.RoomResult
import io.github.jay41chen.danmaku.domain.model.userId
import io.github.jay41chen.danmaku.domain.usecase.DiscardPendingSendUseCase
import io.github.jay41chen.danmaku.domain.usecase.GetRoomUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveAccountStateUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObservePendingSendsUseCase
import io.github.jay41chen.danmaku.domain.usecase.ObserveRoomMessagesUseCase
import io.github.jay41chen.danmaku.domain.usecase.ResendMessageUseCase
import io.github.jay41chen.danmaku.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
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
    private val resendMessage: ResendMessageUseCase,
    private val discardPendingSend: DiscardPendingSendUseCase,
    private val observePendingSends: ObservePendingSendsUseCase,
    private val observeAccountState: ObserveAccountStateUseCase,
    // 進佇列時蓋時間戳用（TimeModule 提供；test 換成固定的 Clock）
    private val clock: Clock,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(publicId: String): RoomViewModel
    }

    // 每按一次有效的重新載入就 +1，內容用 flatMapLatest 跟著它重新載入
    private val reloadTrigger = MutableStateFlow(0)

    // 給訊息 list 的指令。用 Channel：帳號改變時 roomMessages 重新訂閱，新的訂閱接著收，
    // 沒有人在收的空檔送出的指令會留著，不會掉
    private val roomMessagesCommands = Channel<RoomMessagesCommand>(Channel.UNLIMITED)

    // 整個畫面的唯一狀態來源：只經 dispatch → reduceRoom 改，不直接寫
    private val _state = MutableStateFlow(RoomUiState())

    // 官方建議：developer.android.com 的 state production 頁，「When possible, initialize the state production pipeline lazily」；不在 init 啟動非同步工作
    /**
     * 畫面狀態：RoomRoute 收集它。內容、目前使用者的更新都轉成 RoomMsg 進 dispatch。
     */
    val uiState: StateFlow<RoomUiState> = channelFlow {
        launchSourcesIntoReducer()
        // 唯一的輸出：這裡的 send 是 channelFlow 的，不是發彈幕
        _state.collect { send(it) }
    }
        .stateIn(viewModelScope, SharingStarted.Lazily, RoomUiState())

    /**
     * 把外部來源（房間內容、帳號狀態、待送紀錄）接進 reducer；它們只 dispatch，不輸出。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun CoroutineScope.launchSourcesIntoReducer() {
        launch {
            reloadTrigger.flatMapLatest { loadContent() }
                .collect { dispatch(RoomMsg.ContentChanged(it)) }
        }
        launch {
            observeAccountState.execute().collect { dispatch(RoomMsg.AccountChanged(it)) }
        }
        launch {
            pendingSendsOfCurrentAccount().collect { dispatch(RoomMsg.PendingChanged(it)) }
        }
    }

    /**
     * 使用者在錯誤畫面按重新載入時呼叫。
     */
    fun reload() {
        dispatch(RoomMsg.ReloadRequested)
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
     * 使用者在失敗的待送列按重送時呼叫。
     *
     * @param key 待送紀錄的 key。
     */
    fun resend(key: String) {
        dispatch(RoomMsg.ResendRequested(key))
    }

    /**
     * 使用者在待送列按刪除時呼叫。
     *
     * @param key 待送紀錄的 key。
     */
    fun discard(key: String) {
        dispatch(RoomMsg.DiscardRequested(key))
    }

    /**
     * 畫面需要更舊的訊息時呼叫（捲到最舊那端附近，或使用者在失敗列按重試）。
     */
    fun loadOlder() {
        dispatch(RoomMsg.LoadOlderRequested)
    }

    /**
     * 使用者離開過最新一則附近之後又回來時呼叫。
     */
    fun returnToNewest() {
        dispatch(RoomMsg.ReturnToNewestRequested)
    }

    /**
     * 把一個事件交給 reduceRoom 算出新狀態，並執行它要求的命令。
     *
     * @param msg 收到的事件。
     */
    private fun dispatch(msg: RoomMsg) {
        var commandsToRun = emptyList<RoomCommand>()
        // 在 update 裡用 it 算：讀、算、寫是同一個原子步驟，中間插進來的 dispatch 不會被蓋掉
        _state.update {
            val result = reduceRoom(it, msg)
            // 用 = 不用 +=：compareAndSet 失敗會重跑 lambda，只留最後（成功）那次的 commands
            commandsToRun = result.commands
            result.state
        }
        // 命令在 update 之外執行，副作用只會跑一次
        for (command in commandsToRun) {
            when (command) {
                // 只是建立待送紀錄，馬上返回；送出的結果由 pendingSends 的更新經 PendingChanged 回到 reducer
                is RoomCommand.SendMessage -> viewModelScope.launch {
                    sendMessage.execute(
                        publicId = publicId,
                        content = command.content,
                        ownerUserId = command.ownerUserId,
                    )
                }

                is RoomCommand.ResendPending -> viewModelScope.launch { resendMessage.execute(command.key) }

                is RoomCommand.DiscardPending -> viewModelScope.launch {
                    discardPendingSend.execute(
                        command.key
                    )
                }

                // Channel 容量無上限，trySend 一定成功
                RoomCommand.LoadOlder ->
                    roomMessagesCommands.trySend(RoomMessagesCommand.LoadOlder)

                RoomCommand.ReturnToNewest ->
                    roomMessagesCommands.trySend(RoomMessagesCommand.ReturnToNewest)

                RoomCommand.Reload -> reloadTrigger.update { it + 1 }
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

    /**
     * 這間房「目前使用者」的待送紀錄；使用者換人時要跟著換成新使用者的紀錄。
     *
     * @return 目前使用者在這間房的待送 list（每次變動 emit 完整 list）；訪客或還不知道是誰時是空 list。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun pendingSendsOfCurrentAccount(): Flow<List<PendingSend>> {
        return observeAccountState.execute()
            // Guest 要轉成 null 往下傳、不能過濾掉：登出時下游要收到 null 才會切到空的 list，過濾掉會留著上一個帳號的待送列
            .map { it.userId }
            // 比對的是 id：同一個人的 AccountState 再 emit（例如改暱稱）不重新訂閱
            .distinctUntilChanged()
            // 換人時取消舊帳號的訂閱再訂新的（RxJava 的 switchMap）；flatMapMerge 會讓兩個帳號的 list 同時活著、互相蓋掉
            .flatMapLatest { id ->
                observePendingSends.execute(publicId = publicId, userId = id)
            }
    }

    private fun loadContent(): Flow<RoomContent> =
        combine(
            flow { emit(getRoom.execute(publicId)) },
            // 放在 combine 之前：combine 在房間資料回來前只留最新一次 emission，放後面會漏掉中間的 Launch
            flow2 = observeRoomMessages.execute(publicId, commands = roomMessagesCommands.receiveAsFlow())
                .onEach { result ->
                    // effects 是 List，整包一次交給 reducer（它會逐個處理）
                    if (result is RoomMessagesState.Loaded && result.effects.isNotEmpty()) {
                        dispatch(RoomMsg.DanmakuEffects(result.effects, clock.millis()))
                    }
                },
            transform = ::toRoomContent
        )
            .onStart { emit(RoomContent.Loading) }

    private fun toRoomContent(
        roomResult: RoomResult,
        messagesState: RoomMessagesState
    ): RoomContent = when {
        roomResult is RoomResult.Success && messagesState is RoomMessagesState.Loaded ->
            RoomContent.Loaded(
                detail = roomResult.detail,
                messages = messagesState.messages,
                canLoadOlder = messagesState.canLoadOlder,
                olderLoadStatus = messagesState.olderLoadStatus,
            )

        // NotFound 先於 Error：只要有一邊確定房間不存在，重新載入也沒用，直接顯示找不到
        roomResult is RoomResult.NotFound || messagesState is RoomMessagesState.NotFound ->
            RoomContent.NotFound

        else -> RoomContent.Error
    }
}
