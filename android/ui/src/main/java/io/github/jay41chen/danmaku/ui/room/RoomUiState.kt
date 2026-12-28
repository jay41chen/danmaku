package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.RoomDetail

// 訊息內容的長度上限：100 個 Unicode code point（server 數 rune），不是 UTF-16 的 length
const val MAX_MESSAGE_CODE_POINTS = 100

// 排隊等著飛的一則彈幕：enqueuedAtMillis 是進佇列時 Clock 的 epoch 毫秒，舞台用它丟掉排太久的
data class QueuedDanmaku(val message: Message, val enqueuedAtMillis: Long)

// 房間頁的畫面狀態：內容（載入狀態）和輸入框分開，回到 Loading 不會丟掉草稿
data class RoomUiState(
    val content: RoomContent = RoomContent.Loading,
    val input: String = "",
    // 這間房還沒送達的待送紀錄（來自 repository 的 outbox）；是否正在送由它推導，不另存旗標
    val pendingSends: List<PendingSend> = emptyList(),
    val availability: SendAvailability = SendAvailability.Unavailable,
    // 等著飛的即時訊息（舞台飛出去後會通知 ViewModel 移除）
    val launchQueue: List<QueuedDanmaku> = emptyList(),
    // 在這間房被隱藏的使用者（來自 DanmakuEffect.RemoveUser）；舞台據此移除正在飛的彈幕、不再發射他們的訊息
    val danmakuHiddenUserIds: Set<Long> = emptySet(),
    // 目前使用者的 id；訪客或還不知道 = null（舞台用它認出自己的訊息）
    val selfId: Long? = null,
) {
    // 能不能送出：內容已載入、可發言、這間房沒有 Sending 的待送紀錄（一次只送一則；Failed 的不擋）、內容不是空白、且不超過長度上限
    val sendEnabled: Boolean
        get() {
            if (content !is RoomContent.Loaded) {
                return false
            }
            if (availability != SendAvailability.Allowed) {
                return false
            }
            if (pendingSends.any { it.status is PendingSendStatus.Sending }) {
                return false
            }
            if (input.isBlank()) {
                return false
            }
            val count = input.codePointCount(0, input.length)
            return count <= MAX_MESSAGE_CODE_POINTS
        }

    // 要顯示的待送紀錄：已載入的訊息裡有同一個 idempotencyKey（WebSocket 比 POST 回應先把這則送到）的就藏起來，免得同一則出現兩次
    val visiblePendingSends: List<PendingSend>
        get() {
            val loaded = content as? RoomContent.Loaded ?: return pendingSends
            val deliveredKeys = loaded.messages.mapNotNullTo(HashSet()) { it.idempotencyKey }
            return pendingSends.filterNot { it.key in deliveredKeys }
        }
}

// 房間內容的載入狀態；messages 依 id 由小到大（由 repository 排好）
sealed interface RoomContent {
    data object Loading : RoomContent
    // canLoadOlder、olderLoadStatus 原樣來自 RoomMessagesState.Loaded
    data class Loaded(
        val detail: RoomDetail,
        val messages: List<Message>,
        val canLoadOlder: Boolean = false,
        val olderLoadStatus: OlderLoadStatus = OlderLoadStatus.Idle,
    ) : RoomContent
    data object NotFound : RoomContent
    data object Error : RoomContent
}

// 目前的使用者能不能發言，由 AccountState 推導
enum class SendAvailability {
    // 已登入
    Allowed,

    // 訪客：顯示「登入後發言」
    LoginRequired,

    // 使用者資料載入中：先不讓輸入
    Unavailable,
}
