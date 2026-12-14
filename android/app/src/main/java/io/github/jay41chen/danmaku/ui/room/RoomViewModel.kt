package io.github.jay41chen.danmaku.ui.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jay41chen.danmaku.domain.model.CurrentUser
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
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

    // 每按一次有效的重試就 +1，content 用 flatMapLatest 跟著它重新載入
    private val retryTrigger = MutableStateFlow(0)

    // 輸入框狀態，只有 ViewModel 寫；做判斷時讀這裡（讀寫同源，3.21）
    private data class RoomForm(
        val input: String = "",
        val isSending: Boolean = false,
        val sendError: SendMessageResult.Error? = null,
    )

    private val _form = MutableStateFlow(RoomForm())

    // 彈幕的待發射佇列與被隱藏名單放在同一份狀態：RemoveUser 要同時改兩個欄位，一次 update 才不會有「名單有他、佇列還有他的訊息」的中間狀態
    private data class DanmakuQueue(
        // 等彈幕帶發射的即時訊息，舊的在前
        val toLaunch: List<QueuedDanmaku> = emptyList(),
        // 在這間房被隱藏的使用者：他們的彈幕要移除、不再發射
        val hiddenUserIds: Set<Long> = emptySet(),
    ) {
        // 拿掉佇列裡訊息符合條件的項目，回傳新的狀態（名單不變）
        fun removeFromLaunchQueue(predicate: (Message) -> Boolean): DanmakuQueue =
            copy(toLaunch = toLaunch.filterNot { predicate(it.message) })
    }

    // 由 loadContent 的上游依 DanmakuEffect 更新；舞台飛出去後經 onLaunched 移除
    private val _danmaku = MutableStateFlow(DanmakuQueue())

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
        flow4 = _danmaku,
    ) { content, user, form, danmaku ->
        RoomUiState(
            content = content,
            input = form.input,
            isSending = form.isSending,
            sendError = form.sendError,
            availability = user.toAvailability(),
            launchQueue = danmaku.toLaunch,
            danmakuHiddenUserIds = danmaku.hiddenUserIds,
            selfId = (user as? CurrentUser.Loaded)?.user?.id,
        )
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RoomUiState())

    // 目前使用者 → 能不能發言：已登入可送、訪客要先登入
    private fun CurrentUser.toAvailability(): SendAvailability = when (this) {
        is CurrentUser.Loaded -> SendAvailability.Allowed
        CurrentUser.Guest -> SendAvailability.LoginRequired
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
        _danmaku.update { it.removeFromLaunchQueue { msg -> msg.id == id } }
    }

    private fun loadContent(): Flow<RoomContent> =
        combine(
            flow { emit(getRoom.run(publicId)) },
            // 放在 combine 之前：combine 在房間資料回來前只留最新一次 emission、stateIn 的讀取端也會合併，放後面會漏掉中間的 Launch
            flow2 = observeRoomMessages.run(publicId)
                .onEach(::applyDanmakuEffects),
            transform = ::toRoomContent
        )
            .onStart { emit(RoomContent.Loading) }

    /**
     * 依這次 emission 的 effects 更新彈幕佇列與被隱藏名單；不是 Success 就不做事。
     *
     * @param result observeRoomMessages 的這一次 emission。
     */
    private fun applyDanmakuEffects(result: RoomMessagesResult) {
        if (result !is RoomMessagesResult.Success) return
        // effects 是 List，每一個都要處理（不能只取第一個）
        result.effects.forEach { effect ->
            when (effect) {
                is DanmakuEffect.Launch -> {
                    // 讀和算都在 update 的 lambda 裡：兩次 emission 接連到時不會互相蓋掉
                    // 蓋進佇列的時間：舞台據此丟掉排太久的（畫面不在前景時累積的），見 isStaleDanmaku
                    val queued = QueuedDanmaku(effect.message, clock.millis())
                    _danmaku.update { it.copy(toLaunch = it.toLaunch + queued) }
                }

                is DanmakuEffect.RemoveUser -> {
                    // 同一次 update 改佇列和名單，沒有中間狀態
                    _danmaku.update {
                        it.removeFromLaunchQueue { msg -> msg.userId == effect.userId }
                            .copy(hiddenUserIds = it.hiddenUserIds + effect.userId)
                    }
                }
            }
        }
    }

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
