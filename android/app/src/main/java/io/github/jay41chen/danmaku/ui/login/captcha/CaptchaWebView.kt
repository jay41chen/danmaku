package io.github.jay41chen.danmaku.ui.login.captcha

import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 放一個跑 captcha 頁的 WebView。
 *
 * @param siteKey 現在要驗證的 Turnstile site key；null 表示不用驗證。
 * @param onEvent 頁面和 WebView 回報的事件。
 * @param modifier 大小由呼叫端決定（閒置時高度是 0）。
 */
@Composable
fun CaptchaWebView(
    siteKey: String?,
    onEvent: (CaptchaEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 刻意用 remember：重建的 WebView 是還沒載入的狀態，rememberSaveable 會還原出錯誤的 true
    var pageLoaded by remember { mutableStateOf(false) }
    val currentOnEvent by rememberUpdatedState(onEvent)   // factory 只跑一次，用這個才拿得到最新的 onEvent

    AndroidView(
        factory = { context ->
            WebView(context).apply {
                loadCaptchaPage { event ->
                    if (event == CaptchaEvent.PageLoaded) {
                        pageLoaded = true
                    }
                    currentOnEvent(event)
                }
            }
        },
        // siteKey 或 pageLoaded 改變時會再跑一次
        update = { webView ->
            // 頁面載入完才傳，否則這次呼叫會不見（等 captcha 時轉手機就會遇到）
            if (pageLoaded) {
                webView.setCaptchaSiteKey(siteKey)
            }
        },
        // 只是離開畫面不會釋放 WebView；destroy 才會停掉頁面並釋放
        onRelease = { webView ->
            webView.destroy()
        },
        modifier = modifier,
    )
}
