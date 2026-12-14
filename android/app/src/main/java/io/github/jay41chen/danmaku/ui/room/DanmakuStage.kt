package io.github.jay41chen.danmaku.ui.room

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.jay41chen.danmaku.domain.model.Message

// 正在飛的一則：lane 是軌道編號、widthPx 是量出來的寬度（自己的訊息已含框的 padding）、isSelf 決定要不要畫框
private data class FlyingDanmaku(
    val message: Message,
    val lane: Int,
    val widthPx: Float,
    val isSelf: Boolean,
)

// 自己的訊息的框：水平 padding（量寬度和畫的時候要一致）與框線粗細
// 框線只畫在 border() 上、不佔版面大小，所以量寬度只算 padding，不算 SelfBorderWidth
private val SelfPaddingHorizontal = 6.dp
private val SelfBorderWidth = 1.dp

// 彈幕用的文字樣式：量寬度和畫的時候要用同一個
@Composable
internal fun danmakuTextStyle(): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)

/**
 * 彈幕舞台：把 launchQueue 裡的即時訊息依軌道規則飛過去；飛行中的項目放在 compose 的 state list（對照 web 是命令式 DOM）。
 * 舞台本身不顯示文字給輔助工具：下面的列表已經有同樣的文字。
 *
 * @param launchQueue 等著飛的訊息（含進佇列時間）；每則處理完（飛、丟掉或排太久過期）都會呼叫 onLaunched。
 * @param hiddenUserIds 在這間房被隱藏的使用者；他們正在飛的彈幕要移除、之後的訊息不發射。
 * @param selfId 目前使用者的 id；訪客或未知 = null。
 * @param laneCount 軌道數；舞台高度 = 軌道數 × 軌道高度（由呼叫端依可用高度算出）。
 * @param onLaunched 一則 launchQueue 的訊息處理完時呼叫，參數是訊息 id。
 * @param nowMillis 現在時間（epoch ms），和 ViewModel 記錄入列時間用同一個 Clock。
 */
@Composable
fun DanmakuStage(
    launchQueue: List<QueuedDanmaku>,
    hiddenUserIds: Set<Long>,
    selfId: Long?,
    laneCount: Int,
    onLaunched: (Long) -> Unit,
    nowMillis: () -> Long,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val laneHeight = DANMAKU_LANE_HEIGHT_DP.dp
    val textMeasurer = rememberTextMeasurer()
    val textStyle = danmakuTextStyle()

    var stageWidth by remember { mutableFloatStateOf(0f) }
    val flying = remember { mutableStateListOf<FlyingDanmaku>() }
    // 以 laneCount 當 key：軌道數變了就整個重建（轉螢幕會重建 Activity，通常不會發生）
    val lanes = remember(laneCount) { MutableList<LaneItem?>(laneCount) { null } }
    // 已經處理過（飛了或丟了）、但 ViewModel 還沒把它從 launchQueue 移掉的 id；避免佇列重組時同一則被再判斷一次
    val handledIds = remember { HashSet<Long>() }

    // 發射：佇列有新的、或舞台寬度量出來了就跑；寬度還是 0 就先不處理（訊息留在佇列）
    // 軌道數改變時重啟，拿到新的 lanes（effect 的 lambda 抓的是啟動當下的 lanes；不重啟會把彈幕排進已不存在的軌道、被 clipToBounds 切掉）
    LaunchedEffect(launchQueue, stageWidth, hiddenUserIds, laneCount) {
        if (stageWidth <= 0f) return@LaunchedEffect
        handledIds.retainAll(launchQueue.map { it.message.id }.toSet())
        val selfExtraPx = with(density) { (SelfPaddingHorizontal * 2).toPx() }
        val gapPx = with(density) { DANMAKU_ENTRY_GAP_DP.dp.toPx() }
        // 現在時間：時間來源和 ViewModel 入列時間是同一個 Clock（由參數傳入），test 換成 Clock.fixed 時兩邊一致
        val now = nowMillis()
        for (queued in launchQueue) {
            val message = queued.message
            // 過期的（畫面不在前景時累積的）不飛，但下面照樣通知 onLaunched 讓它離開佇列
            val stale = isStaleDanmaku(queued.enqueuedAtMillis, now)
            if (handledIds.add(message.id) && !stale && message.userId !in hiddenUserIds && flying.none { it.message.id == message.id }) {
                val isSelf = message.userId != null && message.userId == selfId
                val textWidth = textMeasurer.measure(
                    text = message.content,
                    style = textStyle,
                    maxLines = 1,
                    softWrap = false,
                ).size.width
                val width = textWidth + if (isSelf) selfExtraPx else 0f
                val t = SystemClock.uptimeMillis()
                val lane = pickLane(lanes, width, t, stageWidth, DANMAKU_DURATION_MS, isSelf, gapPx)
                if (lane != null) {
                    lanes[lane] = LaneItem(t, width)
                    flying += FlyingDanmaku(message, lane, width, isSelf)
                }
            }
            // 放不下被丟掉、過期的也要通知：它屬於這次事件，留在佇列只會一直重判
            onLaunched(message.id)
        }
    }

    // 明寫的移除：來自 reducer 的 DanmakuEffect.RemoveUser（經 ViewModel 變成 hiddenUserIds），飛行中的也要一起消失
    LaunchedEffect(hiddenUserIds) {
        flying.removeAll { it.message.userId in hiddenUserIds }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(laneHeight * laneCount)
            .clipToBounds()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
            .clearAndSetSemantics {}
            .onSizeChanged { stageWidth = it.width.toFloat() },
    ) {
        for (item in flying) {
            // for 迴圈裡的 state 跟著位置、不是跟著 item；前面的飛完被移除時，後面的會接手它的 Animatable。用 id 包住，state 跟著訊息走
            key(item.message.id) {
                FlyingItem(
                    item = item,
                    stageWidthPx = stageWidth,
                    laneHeight = laneHeight,
                    onFinished = { flying.remove(item) },
                )
            }
        }
    }
}

/**
 * 一則飛行中的彈幕：從舞台右緣外飛到左緣外，飛完呼叫 onFinished。
 *
 * @param item 要飛的那一則（軌道、寬度、是不是自己的）。
 * @param stageWidthPx 舞台寬度（px），起點。
 * @param laneHeight 一條軌道的高度。
 * @param onFinished 飛完時呼叫（呼叫端會把它從 flying 移除）。
 */
@Composable
private fun FlyingItem(
    item: FlyingDanmaku,
    stageWidthPx: Float,
    laneHeight: Dp,
    onFinished: () -> Unit,
) {
    // remember 讓重組時保留同一個 Animatable（不然每次重組都回到起點）；沒有 key：舞台寬度之後變了（轉螢幕），飛行中的照原路線飛完（同 web）。
    // 起點＝舞台寬：Text 被擺在 x = 0，往右推一個舞台寬，剛好整個在右邊外面
    val x = remember { Animatable(stageWidthPx) }

    // 外層 key 已保證一則訊息一個 FlyingItem，只要進場時跑一次；animateTo 是 suspend，飛完才往下呼叫 onFinished
    LaunchedEffect(Unit) {
        x.animateTo(
            // 終點＝負的文字寬：右緣剛好離開左邊
            targetValue = -item.widthPx,
            animationSpec = tween(
                durationMillis = DANMAKU_DURATION_MS.toInt(),
                easing = LinearEasing,
            ),
        )
        onFinished()
    }

    // MaterialTheme 只能在 composable body 讀，所以在 lambda 外算好；
    // border 在 padding 前面，padding 才在框裡面（border 只畫線、不加版面大小，padding 才加寬）；
    // 這組 modifier 接在「固定軌道高度＋垂直置中」後面，所以框只包住文字（上下與軌道邊緣留空隙），不會撐滿整條軌道
    val selfStyle = if (item.isSelf) {
        Modifier
            .border(
                width = SelfBorderWidth,
                color = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(6.dp)
            )
            .padding(horizontal = SelfPaddingHorizontal)
    } else {
        Modifier
    }

    Text(
        text = item.message.content,
        style = danmakuTextStyle(),
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            // 為什麼放最前面：Text 是舞台 Box 的子節點，maxWidth = 舞台寬；softWrap=false 加預設 Clip 時，超過舞台寬的長訊息只會畫出前 W px，
            // 但動畫用的是完整寬度。unbounded 讓 Text（含自己的框與 padding）照完整寬度量；舞台的 clipToBounds 仍會切掉帶外的部分
            .wrapContentWidth(align = Alignment.Start, unbounded = true)
            // 用 lambda 版：x.value 在 draw 階段才讀，每一幀只重新合成圖層、不重組也不重新 layout（官方 graphics modifiers 頁：做動畫時優先用 lambda 版）；
            // translationX / translationY 是 px，laneHeight 是 Dp 要 toPx()
            .graphicsLayer {
                translationX = x.value
                translationY = item.lane * laneHeight.toPx()
            }
            // 順序：wrapContentWidth（完整寬度）→ graphicsLayer（平移）→ 固定軌道高度並垂直置中 → selfStyle（框＋水平 padding）。
            // 都在 graphicsLayer 後面，框才會跟著文字一起平移；selfStyle 在置中後面，框才貼著文字而不是整條軌道。
            // 水平方向只多了 selfStyle 的 padding（SelfPaddingHorizontal），和發射迴圈量寬度時加的 selfExtraPx 一致；border 不佔版面
            .height(laneHeight)
            .wrapContentHeight(Alignment.CenterVertically)
            .then(selfStyle),
    )
}
