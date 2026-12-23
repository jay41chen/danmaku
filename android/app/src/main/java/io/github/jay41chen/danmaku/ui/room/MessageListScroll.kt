package io.github.jay41chen.danmaku.ui.room

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus

private const val NEAR_NEWEST_MAX_INDEX = 5
private const val PREFETCH_DISTANCE = 20

// 「要不要更舊的一頁」看的東西；任何一個變了就重新判斷一次
private data class LoadOlderInputs(
    val lastVisibleIndex: Int,
    val totalItemCount: Int,
    val canLoadOlder: Boolean,
    val olderLoadStatus: OlderLoadStatus,
)

/**
 * 依列表目前的位置，判斷使用者是不是在最新一則附近。
 *
 * @param firstVisibleIndex 畫面上第一個可見 item 的 index；index 0 是最新的（畫面最下面），越往上（越舊）越大。
 * @return true = 在最新一則附近。
 */
internal fun isNearNewest(firstVisibleIndex: Int): Boolean {
    return firstVisibleIndex <= NEAR_NEWEST_MAX_INDEX
}

/**
 * 判斷現在要不要向上要一頁更舊的訊息。
 *
 * @param lastVisibleIndex 畫面上最後一個可見 item（最上面、最舊的那個）的 index；畫面上沒有任何 item 時是 -1。
 * @param totalItemCount 列表的 item 總數（訊息、待送列、狀態列都算）。
 * @param canLoadOlder 現在可以再要一頁更舊的。
 * @param olderLoadStatus 「抓更舊一頁」的 request 目前的狀態。
 * @return true = 現在就要。
 */
internal fun shouldLoadOlder(
    lastVisibleIndex: Int,
    totalItemCount: Int,
    canLoadOlder: Boolean,
    olderLoadStatus: OlderLoadStatus,
): Boolean {
    // Failed 之後只有「重試」按鈕能再抓，捲動不行，所以只有 Idle 才放行
    if (!canLoadOlder || olderLoadStatus != OlderLoadStatus.Idle || totalItemCount == 0) {
        return false
    }
    // index 從 0 開始，所以最後一個 item 是 totalItemCount - 1
    val remainingCount = (totalItemCount - 1) - lastVisibleIndex
    return remainingCount <= PREFETCH_DISTANCE
}

/**
 * 判斷列表最舊那端要不要顯示「抓更舊一頁」的狀態列。
 *
 * @param olderLoadStatus 「抓更舊一頁」的 request 目前的狀態。
 * @param canLoadOlder 現在可以再要一頁更舊的。
 * @return true = 要顯示。
 */
internal fun shouldShowOlderLoadRow(olderLoadStatus: OlderLoadStatus, canLoadOlder: Boolean): Boolean {
    return when (olderLoadStatus) {
        OlderLoadStatus.Idle -> false
        OlderLoadStatus.Loading -> true
        // 失敗後 list 可能又滿到上限：這時按「重試」不會有反應，所以不顯示
        OlderLoadStatus.Failed -> canLoadOlder
    }
}

/**
 * 依列表現在的狀態，算出「有新訊息時要不要自動捲到最底下」的新值。
 *
 * @param current 目前的值。
 * @param isScrolling 列表現在是不是在捲動中。
 * @param firstVisibleIndex 畫面上第一個可見 item 的 index；0 是最新的。
 * @return true = 要自動捲。
 */
internal fun nextShouldAutoScroll(
    current: Boolean,
    isScrolling: Boolean,
    firstVisibleIndex: Int,
): Boolean {
    return when {
        // 在最新附近就算，不必在捲動：收起鍵盤後畫面變高，最新一則可能回到畫面上（也可能被切掉幾 px）
        isNearNewest(firstVisibleIndex) -> true
        isScrolling -> false
        // 離得遠又沒在捲動就維持原值：一次來很多則時，使用者沒動手 index 也會變
        else -> current
    }
}

/**
 * 記住「有新訊息時要不要自動捲到最底下」；依列表的狀態更新，規則見 [nextShouldAutoScroll]。
 *
 * @param listState 訊息列表的捲動狀態。
 * @return true = 要自動捲。
 */
@Composable
internal fun rememberShouldAutoScroll(listState: LazyListState): Boolean {
    // 用 rememberSaveable 不用 remember：轉螢幕會重建畫面，remember 的值會忘掉、變回 true，
    // 但 listState 還記得捲動位置，正在看舊訊息的人就會被捲回最底下
    var shouldAutoScroll by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.isScrollInProgress to listState.firstVisibleItemIndex
        }.collect { (isScrolling, firstVisibleIndex) ->
            shouldAutoScroll = nextShouldAutoScroll(
                current = shouldAutoScroll,
                isScrolling = isScrolling,
                firstVisibleIndex = firstVisibleIndex,
            )
        }
    }
    return shouldAutoScroll
}

/**
 * 訊息列表的兩個自動行為：有新訊息時要自動捲到最底下；接近最舊那端時要更舊的一頁。
 *
 * @param listState 訊息列表的捲動狀態。
 * @param shouldAutoScroll 有新訊息時要不要自動捲到最底下（[rememberShouldAutoScroll] 的結果）。
 * @param newestMessageId 已載入訊息裡最新那則的 id；沒有訊息時是 null。
 * @param pendingSendCount 列表底部待送列的數量。
 * @param canLoadOlder 現在可以再要一頁更舊的。
 * @param olderLoadStatus 「抓更舊一頁」的 request 目前的狀態。
 * @param onLoadOlder 要更舊的一頁時呼叫。
 */
@Composable
internal fun MessageListScrollEffects(
    listState: LazyListState,
    shouldAutoScroll: Boolean,
    newestMessageId: Long?,
    pendingSendCount: Int,
    canLoadOlder: Boolean,
    olderLoadStatus: OlderLoadStatus,
    onLoadOlder: () -> Unit,
) {
    // shouldAutoScroll 故意不當 key：否則慢慢捲回底部附近時，沒有新訊息列表也會跳到最底下
    LaunchedEffect(
        pendingSendCount,
        newestMessageId,
    ) {
        // 正在捲就不搶：scrollToItem 會打斷往上甩的滑動；這則不補捲，等下一則進來再跟上
        if (shouldAutoScroll && !listState.isScrollInProgress) {
            listState.scrollToItem(0)
        }
    }

    // 下面的 effect 只啟動一次，不這樣包的話它看到的一直是剛進房間時的值
    // （例如 canLoadOlder = false）
    val currentCanLoadOlder by rememberUpdatedState(canLoadOlder)
    val currentOlderLoadStatus by rememberUpdatedState(olderLoadStatus)
    val currentOnLoadOlder by rememberUpdatedState(onLoadOlder)

    LaunchedEffect(listState) {
        snapshotFlow {
            val lastVisibleIndex = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            // 總數也一起觀察：列表變長後使用者仍在最舊端附近時，總數改變會再觸發一次判斷
            val totalItemCount = listState.layoutInfo.totalItemsCount
            // canLoadOlder、狀態也要觀察：一頁回來後總數可能沒變（整頁被濾掉或被丟掉）
            LoadOlderInputs(
                lastVisibleIndex,
                totalItemCount,
                currentCanLoadOlder,
                currentOlderLoadStatus
            )
        }.collect { inputs ->
            val shouldLoad = shouldLoadOlder(
                inputs.lastVisibleIndex,
                inputs.totalItemCount,
                inputs.canLoadOlder,
                inputs.olderLoadStatus,
            )
            if (shouldLoad) {
                currentOnLoadOlder.invoke()
            }
        }
    }
}
