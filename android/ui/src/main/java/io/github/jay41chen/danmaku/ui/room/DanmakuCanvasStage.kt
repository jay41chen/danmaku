package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 一則飛行中的彈幕：發射計畫＋量好的文字排版（畫的時候直接用，不用每幀重量）
private data class CanvasDanmaku(val launch: DanmakuLaunch, val layout: TextLayoutResult)

/**
 * 彈幕舞台（B4b 版）：發射決策和 DanmakuStage 共用 DanmakuLauncher，但畫法不同：
 * 所有彈幕在單一 Canvas 裡畫，位置由 frame clock 驅動（每幀算 x），不是每則一個 Text + Animatable。
 *
 * @param launchQueue 等著飛的訊息（含進佇列時間）；每則處理完（飛、丟掉或排太久過期）都會呼叫 onLaunched。
 * @param hiddenUserIds 在這間房被隱藏的使用者；他們正在飛的彈幕要移除、之後的訊息不發射。
 * @param selfId 目前使用者的 id；訪客或未知 = null。
 * @param laneCount 軌道數；舞台高度 = 軌道數 × 軌道高度（由呼叫端依可用高度算出）。
 * @param laneHeight 一條軌道的高度；由呼叫端依字體大小算出（見 danmakuLaneHeight），大字體時比 DANMAKU_LANE_HEIGHT_DP 高。
 * @param onLaunched 一則 launchQueue 的訊息處理完時呼叫，參數是訊息 id。
 * @param nowMillis 現在時間（epoch ms），和 ViewModel 記錄入列時間用同一個 Clock。
 */
@Composable
fun DanmakuCanvasStage(
    launchQueue: List<QueuedDanmaku>,
    hiddenUserIds: Set<Long>,
    selfId: Long?,
    laneCount: Int,
    laneHeight: Dp,
    onLaunched: (Long) -> Unit,
    nowMillis: () -> Long,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val textStyle = danmakuTextStyle()
    // MaterialTheme 只能在 composable body 讀，所以顏色在 Canvas lambda 外取好
    val textColor = textStyle.color
    val selfBorderColor = MaterialTheme.colorScheme.primary
    val stageBorderColor = MaterialTheme.colorScheme.outlineVariant

    var stageWidth by remember { mutableFloatStateOf(0f) }
    val flying = remember { mutableStateListOf<CanvasDanmaku>() }
    // 目前這一幀的時間（frame clock，毫秒）；Canvas 的 draw lambda 讀它，變了只重畫、不重組
    val frameMillis = remember { mutableLongStateOf(0L) }
    // 以 laneCount 當 key：軌道數變了就整個重建
    val launcher = remember(laneCount) { DanmakuLauncher(laneCount) }

    // 發射：同 DanmakuStage，差別是軌道時間用 frame clock，和畫的時候的時間是同一個基準
    LaunchedEffect(launchQueue, stageWidth, hiddenUserIds, laneCount) {
        if (stageWidth <= 0f) return@LaunchedEffect
        val selfExtraPx = with(density) { (SelfPaddingHorizontal * 2).toPx() }
        val gapPx = with(density) { DANMAKU_ENTRY_GAP_DP.dp.toPx() }
        val frameNow = withFrameMillis { it }
        val launches = launcher.launch(
            queue = launchQueue,
            hiddenUserIds = hiddenUserIds,
            selfId = selfId,
            stageWidthPx = stageWidth,
            nowEpochMillis = nowMillis(),
            laneTimeMillis = frameNow,
            gapPx = gapPx,
            selfExtraPx = selfExtraPx,
            isFlying = { id -> flying.any { it.launch.message.id == id } },
            textWidthPx = {
                textMeasurer.measure(
                    it,
                    textStyle,
                    maxLines = 1,
                    softWrap = false
                ).size.width.toFloat()
            },
            onLaunched = onLaunched,
        )
        for (launch in launches) {
            // 這裡再量一次是為了留下 TextLayoutResult 給 Canvas 畫；通常是快取命中（TextMeasurer 有小容量的 LRU 快取，
            // 連發很多則時前面的可能被丟出快取而重新量；重新量只是多花一點時間，結果相同）
            val layout = textMeasurer.measure(
                text = launch.message.content,
                style = textStyle,
                maxLines = 1,
                softWrap = false,
            )
            flying += CanvasDanmaku(launch, layout)
        }
    }

    // 明寫的移除：被隱藏的使用者正在飛的彈幕要一起消失
    LaunchedEffect(hiddenUserIds) {
        flying.removeAll { it.launch.message.userId in hiddenUserIds }
    }

    // 只有「空 ↔ 不空」切換時才變（flying 每加減一則不會觸發重組）
    val hasFlying by remember { derivedStateOf { flying.isNotEmpty() } }

    // frame clock：有彈幕在飛才跑。hasFlying 變 true 時 effect 重啟、迴圈每幀跑；
    // 飛完清空時迴圈自己結束，房間沒彈幕時不要求任何幀（省電、UI test 才等得到 idle）。
    // 離開畫面時 coroutine 被取消。
    LaunchedEffect(hasFlying) {
        while (flying.isNotEmpty()) {
            // 寫 frameMillis 和移除都放在 lambda 裡：lambda 在這一幀的動畫 callback 階段執行，
            // 排在這一幀 layout/draw 之前，所以 Canvas 畫這一幀時一定看到新時間＋清過的清單。
            withFrameMillis { frame ->
                frameMillis.longValue = frame
                // 移除放在這裡、不放在 draw：draw 裡寫 state 會讓 draw 一直被 invalidate（重畫迴圈），而且 draw 正在走訪 flying 時從裡面刪會 ConcurrentModification。
                // removeAll 自己走訪自己刪，不會有這個問題。
                flying.removeAll { item -> isDanmakuFinished(item.launch.startMillis, frame) }
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(laneHeight * laneCount)
            .clipToBounds()
            .border(1.dp, stageBorderColor)
            .clearAndSetSemantics {}
            .onSizeChanged { stageWidth = it.width.toFloat() },
    ) {
        // 這個 lambda 只負責畫「現在這一刻」：上面的 frame loop 更新 frameMillis，這裡讀它所以變了只重畫、不重組
        val now = frameMillis.longValue
        val laneHeightPx = laneHeight.toPx()
        for (item in flying) {
            val x = danmakuX(stageWidth, item.launch.widthPx, item.launch.startMillis, now)
            // 在軌道內垂直置中
            val y = item.launch.lane * laneHeightPx + (laneHeightPx - item.layout.size.height) / 2f
            val textOffset = if (item.launch.isSelf) SelfPaddingHorizontal.toPx() else 0f
            drawText(
                textLayoutResult = item.layout,
                color = textColor,
                topLeft = Offset(x + textOffset, y),
            )
            if (item.launch.isSelf) {
                drawRoundRect(
                    color = selfBorderColor,
                    topLeft = Offset(x, y),
                    size = Size(item.launch.widthPx, item.layout.size.height.toFloat()),
                    cornerRadius = CornerRadius(SelfCornerRadius.toPx()),
                    style = Stroke(width = SelfBorderWidth.toPx()),
                )
            }
        }
    }
}
