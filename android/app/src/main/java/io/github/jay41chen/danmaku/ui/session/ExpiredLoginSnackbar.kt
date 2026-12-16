package io.github.jay41chen.danmaku.ui.session

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.github.jay41chen.danmaku.domain.model.ExpiredLogin

/**
 * 登入過期提示：顯示 Snackbar，顯示完通知呼叫端清掉提示。整個 app 只在 MainActivity 用一次。
 *
 * @param notice 要提示的過期帳號；null 代表沒有提示。
 * @param snackbarHostState 用來顯示 Snackbar 的 host（跟 Scaffold 的 snackbarHost 同一個）。
 * @param onShown Snackbar 消失之後呼叫，參數是 notice 的 userId。
 */
@Composable
fun ExpiredLoginSnackbar(
    notice: ExpiredLogin?,
    snackbarHostState: SnackbarHostState,
    onShown: (Long) -> Unit,
) {
    // key = notice：換成另一個帳號的新提示會重啟 effect，顯示新的
    // 顯示中如果 Activity 重建（例如旋轉），effect 被取消、showSnackbar 丟 CancellationException，onShown 不會執行，
    // 提示還在，重建後會再顯示一次（at-least-once，接受）
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        snackbarHostState.showSnackbar("${notice.username} 的登入已過期，請重新登入")
        onShown(notice.userId)
    }
}
