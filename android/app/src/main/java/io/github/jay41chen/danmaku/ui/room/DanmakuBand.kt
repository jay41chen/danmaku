package io.github.jay41chen.danmaku.ui.room

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// 彈幕帶：依 USE_CANVAS_DANMAKU 選 Text 版（DanmakuStage）或 Canvas 版（DanmakuCanvasStage）
@Composable
internal fun DanmakuBand(
    launchQueue: List<QueuedDanmaku>,
    hiddenUserIds: Set<Long>,
    selfId: Long?,
    laneCount: Int,
    onLaunched: (Long) -> Unit,
    nowMillis: () -> Long,
    modifier: Modifier = Modifier,
) {
    if (USE_CANVAS_DANMAKU) {
        DanmakuCanvasStage(
            launchQueue = launchQueue,
            hiddenUserIds = hiddenUserIds,
            selfId = selfId,
            laneCount = laneCount,
            onLaunched = onLaunched,
            nowMillis = nowMillis,
            modifier = modifier,
        )
    } else {
        DanmakuStage(
            launchQueue = launchQueue,
            hiddenUserIds = hiddenUserIds,
            selfId = selfId,
            laneCount = laneCount,
            onLaunched = onLaunched,
            nowMillis = nowMillis,
            modifier = modifier,
        )
    }
}
