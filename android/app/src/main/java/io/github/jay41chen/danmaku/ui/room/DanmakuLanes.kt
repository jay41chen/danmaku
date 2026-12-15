package io.github.jay41chen.danmaku.ui.room

import androidx.compose.ui.unit.Dp

// 彈幕軌道的核心邏輯（純 Kotlin）：決定新的一則能不能放進某條軌道、放哪一條。
// 規則與 web 的 client/src/realtime/danmaku.ts 相同；差別：軌道數依可用高度動態決定（2..6，見 danmakuLaneCount；web 固定 10，手機螢幕較小）、進場間隔由呼叫端以 dp 換算成 px 傳入。

// 飛過整個舞台的固定時長
const val DANMAKU_DURATION_MS = 8000L

// 軌道數上下限：實際軌道數由可用高度決定（見 danmakuLaneCount）
const val DANMAKU_MAX_LANE_COUNT = 6
const val DANMAKU_MIN_LANE_COUNT = 2

// 彈幕帶最多佔內容區高度的比例
const val DANMAKU_MAX_HEIGHT_FRACTION = 0.3f

// 軌道高度（dp）的最小值：字體放大時實際高度會更高（見 danmakuLaneHeight）
const val DANMAKU_LANE_HEIGHT_DP = 32

// 同一條軌道前後兩則的最小進場間隔（dp），呼叫端換成 px 後當 gapPx 傳進來
const val DANMAKU_ENTRY_GAP_DP = 16

// 排隊超過這麼久的彈幕不再飛：3 秒比模擬器卡頓時 effect 到起飛的 1.5–3 秒延遲長，正常訊息不會被誤丟；
// 房間畫面不在前景時（例如訪客去登入頁再回來）累積的 Launch 就不會一次全飛出來，同 web 分頁隱藏時不飛
const val DANMAKU_MAX_QUEUE_AGE_MS = 3000L

/**
 * 判斷排隊中的彈幕是不是已經過期（不該再飛）。
 *
 * @param enqueuedAtMillis 進入佇列的時間（epoch 毫秒）。
 * @param nowMillis 現在的時間（epoch 毫秒，要和 enqueuedAtMillis 同一個時間基準）。
 * @return 排隊時間超過 DANMAKU_MAX_QUEUE_AGE_MS 就 true（剛好等於不算）。
 */
fun isStaleDanmaku(enqueuedAtMillis: Long, nowMillis: Long): Boolean =
    nowMillis - enqueuedAtMillis > DANMAKU_MAX_QUEUE_AGE_MS

// 某條軌道上「最後發射」的那一則：起飛時間（毫秒）與寬度（px）
data class LaneItem(val start: Long, val width: Float)

/**
 * 判斷新項目能不能放進 prev 所在的軌道。
 *
 * 固定時長模型：每則從右緣外飛到左緣外都花 T，所以速度 v(w) = (W + w) / T，越長的字飛越快。
 * 進場條件：前一則的尾巴已完全進場並留出間隔（v1 * 經過時間 >= 前一則寬度 + gapPx），起點才不會重疊。
 * 出場條件：新項目的頭碰到左緣的時間不早於前一則的尾巴離開左緣的時間（t2 + W / v2 >= prev.start + T）。
 * 兩者都是線性運動，起點與前一則離場這兩個時間點都不重疊，中間就不可能重疊（同 DanmakuFlameMaster 的 willHitInDuration）。
 * 只需檢查每條軌道的最後一則：更早的項目都在最後一則前面、也更早離場；新項目進場時不撞最後一則、離場前追不上最後一則，就不會撞到更前面的。
 * 前提是軌道內每一則都經 canPlace 放入；自己的訊息被 force 硬塞時不保證（可接受，force 本來就允許重疊）。
 *
 * @param prev 這條軌道最後發射的那一則；null = 軌道是空的。
 * @param w2 新項目的寬度（px）。
 * @param t2 新項目的起飛時間（毫秒）。
 * @param W 舞台寬度（px）。
 * @param T 飛過整個舞台的時長（毫秒）。
 * @param gapPx 進場時與前一則的最小間隔（px）。
 * @return 放得下就 true。
 */
fun canPlace(prev: LaneItem?, w2: Float, t2: Long, W: Float, T: Long, gapPx: Float): Boolean {
    if (prev == null) return true
    if (t2 >= prev.start + T) return true
    val v1 = (W + prev.width) / T
    val v2 = (W + w2) / T
    val entry = v1 * (t2 - prev.start) >= prev.width + gapPx
    val exit = t2 + W / v2 >= prev.start + T
    return entry && exit
}

/**
 * 挑軌道：回傳編號最小且放得下的軌道；都放不下時，force（自己的訊息）改塞進最早發射的那條，否則回傳 null（丟掉）。
 *
 * @param lanes 每條軌道最後發射的那一則（null = 空軌道）。
 * @param w2 新項目的寬度（px）。
 * @param t2 新項目的起飛時間（毫秒）。
 * @param W 舞台寬度（px）。
 * @param T 飛過整個舞台的時長（毫秒）。
 * @param force 放不下時是否硬塞（自己的訊息為 true）。
 * @param gapPx 進場時與前一則的最小間隔（px）。
 * @return 軌道編號；null = 放不下且不硬塞（或沒有軌道）。
 */
fun pickLane(
    lanes: List<LaneItem?>,
    w2: Float,
    t2: Long,
    W: Float,
    T: Long,
    force: Boolean,
    gapPx: Float,
): Int? {
    for (i in lanes.indices) {
        if (canPlace(lanes[i], w2, t2, W, T, gapPx)) return i
    }
    if (!force || lanes.isEmpty()) return null
    var best = 0
    var bestStart = Long.MAX_VALUE
    for (i in lanes.indices) {
        val s = lanes[i]?.start ?: Long.MIN_VALUE
        if (s < bestStart) {
            bestStart = s
            best = i
        }
    }
    return best
}

/**
 * 依可用高度算軌道數：彈幕帶最多佔 DANMAKU_MAX_HEIGHT_FRACTION，往下取整，再限制在 MIN..MAX。
 *
 * @param availableHeight 內容區可用高度。
 * @param laneHeight 一條軌道的高度。
 * @return 軌道數（2..6）。
 */
fun danmakuLaneCount(availableHeight: Dp, laneHeight: Dp): Int {
    val raw = (availableHeight.value * DANMAKU_MAX_HEIGHT_FRACTION / laneHeight.value).toInt()
    return raw.coerceIn(DANMAKU_MIN_LANE_COUNT, DANMAKU_MAX_LANE_COUNT)
}

/**
 * 算一條軌道的高度：文字一行的高度加上自己的訊息框的垂直空間，但不低於 min（預設字體下文字放得下，結果就是 min，行為不變）。
 *
 * @param textHeight 一行彈幕文字量出來的高度（跟著字體縮放變大）。
 * @param verticalExtra 自己的訊息的框額外需要的垂直空間（上下框線）。
 * @param min 最小軌道高度。
 * @return 軌道高度。
 */
fun danmakuLaneHeight(textHeight: Dp, verticalExtra: Dp, min: Dp): Dp =
    maxOf(min, textHeight + verticalExtra)

/**
 * 算彈幕目前的 x 座標（左緣，px）：從起飛時的 stageWidthPx 線性移動到飛完時的 -widthPx，
 * 飛完的時間點是 startMillis + DANMAKU_DURATION_MS。
 *
 * @param stageWidthPx 舞台寬度（px），起點。
 * @param widthPx 這則彈幕的寬度（px）。
 * @param startMillis 起飛時間（毫秒）。
 * @param nowMillis 現在時間（毫秒，和 startMillis 同一個時間基準）。
 * @return 現在的左緣 x（px）。
 */
fun danmakuX(stageWidthPx: Float, widthPx: Float, startMillis: Long, nowMillis: Long): Float {
    // 固定時長模型：速度 = (W + w) / T，越長的字飛越快；不夾住上下限，飛完後由呼叫端移除
    val speed = (stageWidthPx + widthPx) / DANMAKU_DURATION_MS
    return stageWidthPx - (nowMillis - startMillis).toFloat() * speed
}

/**
 * 判斷彈幕是不是已經飛完（飛行時間已過）。
 *
 * @param startMillis 起飛時間（毫秒）。
 * @param nowMillis 現在時間（毫秒，和 startMillis 同一個時間基準）。
 * @return 飛行時間已經過了就 true。
 */
fun isDanmakuFinished(startMillis: Long, nowMillis: Long): Boolean {
    // 用 >=：剛好滿 T 時 x = −w，整則已在畫面左邊外，這一幀就可以移除。
    return nowMillis >= startMillis + DANMAKU_DURATION_MS
}
