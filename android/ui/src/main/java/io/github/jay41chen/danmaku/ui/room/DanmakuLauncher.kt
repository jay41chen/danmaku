package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.Message

// 發射計畫：這一則放哪條軌道、多寬、起飛時間
internal data class DanmakuLaunch(
    val message: Message,
    val lane: Int,
    val widthPx: Float,
    val isSelf: Boolean,
    val startMillis: Long,
)

/**
 * 發射決策（純 Kotlin、不依賴 Compose）：決定佇列裡每一則要不要飛、放哪條軌道。
 * 兩種渲染（DanmakuStage、DanmakuCanvasStage）共用，各自只負責把回傳的計畫畫出來。
 *
 * @param laneCount 軌道數；軌道數變了就要重建一個新的 launcher。
 */
internal class DanmakuLauncher(laneCount: Int) {
    private val lanes = MutableList<LaneItem?>(laneCount) { null }

    // 已經處理過（飛了或丟了）、但 ViewModel 還沒把它從 launchQueue 移掉的 id；避免佇列重組時同一則被再判斷一次
    private val handledIds = HashSet<Long>()

    /**
     * 處理一次佇列：回傳這次要飛的項目，每則處理完（飛、丟掉或過期）都呼叫 onLaunched。
     *
     * @param queue 等著飛的訊息（含進佇列時間）。
     * @param hiddenUserIds 被隱藏的使用者；他們的訊息不飛。
     * @param selfId 目前使用者的 id；訪客或未知 = null。
     * @param stageWidthPx 舞台寬度（px），呼叫端要先確認 > 0。
     * @param nowEpochMillis 現在時間（epoch ms），判斷過期用，和 enqueuedAtMillis 同一個 Clock。
     * @param laneTimeMillis 軌道規則與 startMillis 用的時間（B4a 是 SystemClock.uptimeMillis()，B4b 是 frame time）。
     * @param gapPx 同軌道進場最小間隔（px）。
     * @param selfExtraPx 自己的訊息的框多出來的寬度（左右 padding 合計，px）。
     * @param isFlying 這個 id 是否已經在飛（呼叫端的 flying 清單裡有沒有）。
     * @param textWidthPx 量文字寬度（px）。
     * @param onLaunched 一則處理完時呼叫，參數是訊息 id。
     * @return 這次要飛的發射計畫（放不下被丟掉的不在裡面）。
     */
    fun launch(
        queue: List<QueuedDanmaku>,
        hiddenUserIds: Set<Long>,
        selfId: Long?,
        stageWidthPx: Float,
        nowEpochMillis: Long,
        laneTimeMillis: Long,
        gapPx: Float,
        selfExtraPx: Float,
        isFlying: (Long) -> Boolean,
        textWidthPx: (String) -> Float,
        onLaunched: (Long) -> Unit,
    ): List<DanmakuLaunch> {
        handledIds.retainAll(queue.map { it.message.id }.toSet())
        val launched = mutableListOf<DanmakuLaunch>()
        for (queued in queue) {
            val message = queued.message
            // 過期的（畫面不在前景時累積的）不飛，但下面照樣通知 onLaunched 讓它離開佇列
            val stale = isStaleDanmaku(queued.enqueuedAtMillis, nowEpochMillis)
            if (handledIds.add(message.id) && !stale && message.userId !in hiddenUserIds && !isFlying(message.id)) {
                val isSelf = message.userId != null && message.userId == selfId
                val width = textWidthPx(message.content) + if (isSelf) selfExtraPx else 0f
                val lane = pickLane(lanes, width, laneTimeMillis, stageWidthPx, DANMAKU_DURATION_MS, isSelf, gapPx)
                if (lane != null) {
                    lanes[lane] = LaneItem(laneTimeMillis, width)
                    launched += DanmakuLaunch(message, lane, width, isSelf, laneTimeMillis)
                }
            }
            // 放不下被丟掉、過期的也要通知：它屬於這次事件，留在佇列只會一直重判
            onLaunched(message.id)
        }
        return launched
    }
}
