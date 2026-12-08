package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomDetail
import io.github.jay41chen.danmaku.domain.model.SendMessageResult

// 訊息內容的長度上限：100 個 Unicode code point（server 數 rune），不是 UTF-16 的 length
const val MAX_MESSAGE_CODE_POINTS = 100

// 房間頁的畫面狀態：內容（載入狀態）和輸入框分開，回到 Loading 不會丟掉草稿
data class RoomUiState(
    val content: RoomContent = RoomContent.Loading,
    val input: String = "",
    val isSending: Boolean = false,
    val sendError: SendMessageResult.Error? = null,
    val availability: SendAvailability = SendAvailability.Unavailable,
) {
    // 能不能送出：內容已載入、可發言、沒有送出中、內容不是空白、且不超過長度上限
    val sendEnabled: Boolean
        get() {
            if (content !is RoomContent.Loaded) {
                return false
            }
            if (availability != SendAvailability.Allowed) {
                return false
            }
            if (isSending) {
                return false
            }
            if (input.isBlank()) {
                return false
            }
            val count = input.codePointCount(0, input.length)
            return count <= MAX_MESSAGE_CODE_POINTS
        }
}

// 房間內容的載入狀態；messages 依 id 由小到大（由 repository 排好）
sealed interface RoomContent {
    data object Loading : RoomContent
    data class Loaded(val detail: RoomDetail, val messages: List<Message>) : RoomContent
    data object NotFound : RoomContent
    data object Error : RoomContent
}

// 目前的使用者能不能發言，由 CurrentUser 推導
enum class SendAvailability {
    // 已登入
    Allowed,

    // 訪客：顯示「登入後發言」
    LoginRequired,

    // 使用者資料載入中或失敗：先不讓輸入
    Unavailable,
}
