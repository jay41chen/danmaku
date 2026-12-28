package io.github.jay41chen.danmaku.ui.login.captcha

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import io.github.jay41chen.danmaku.ui.R
import io.github.jay41chen.danmaku.ui.login.LoginIntent
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay

private const val TAG = "Captcha"

// renderer 偶爾被系統回收重建就好；一直掛掉代表重建沒有用，別無限重來
private const val MAX_WEBVIEW_REBUILDS = 3

// Turnstile 不用點時幾秒就有結果（含載入 script）；30 秒還沒有就當作卡住，讓使用者重新登入
private const val CAPTCHA_TIMEOUT_MS = 30_000L

// Turnstile widget 高 65px，加上頁面上下的邊距
private val INTERACTIVE_HEIGHT = 88.dp

private enum class WebViewStartupState { Starting, Ready, Unavailable }

/**
 * 登入頁的 captcha 區塊。一出現就在背景準備好 WebView；閒置時看不到也不佔高度。
 *
 * @param siteKey 正在等 captcha 的那次登入的 site key；null 表示沒有在等。
 * @param onIntent 回報 token、失敗或取消。
 */
@Composable
fun LoginCaptcha(
    siteKey: String?,
    onIntent: (LoginIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnIntent by rememberUpdatedState(onIntent)
    val startupState = rememberWebViewStartupState()
    var isInteractive by remember { mutableStateOf(false) }
    // RendererGone 之後加 1，讓 key() 丟掉舊的 WebView 重建一個
    var webViewGeneration by remember { mutableIntStateOf(0) }
    val webViewState =
        if (webViewGeneration > MAX_WEBVIEW_REBUILDS) WebViewStartupState.Unavailable else startupState
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(siteKey) {
        // 移除 widget 時頁面不會再送 interaction_ended，換 siteKey 一律自己歸零
        isInteractive = false
        if (siteKey != null) keyboardController?.hide()
    }
    LaunchedEffect(siteKey, webViewState) {
        if (siteKey != null && webViewState == WebViewStartupState.Unavailable) {
            currentOnIntent(LoginIntent.CaptchaFailed)
        }
    }
    // 使用者可以點選的時間不算；點完重新計時
    LaunchedEffect(siteKey, isInteractive) {
        if (siteKey != null && !isInteractive) {
            delay(CAPTCHA_TIMEOUT_MS)
            currentOnIntent(LoginIntent.CaptchaFailed)
        }
    }

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (siteKey != null) {
            Text(
                text = stringResource(
                    if (isInteractive) R.string.login_captcha_interactive else R.string.login_captcha_verifying,
                ),
                modifier = Modifier
                    .padding(top = 12.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (webViewState == WebViewStartupState.Ready) {
            key(webViewGeneration) {
                CaptchaWebView(
                    siteKey = siteKey,
                    onEvent = { event ->
                        when (event) {
                            is CaptchaEvent.TokenReceived ->
                                currentOnIntent(LoginIntent.CaptchaTokenReceived(event.token))
                            is CaptchaEvent.Failed -> currentOnIntent(LoginIntent.CaptchaFailed)
                            // 事件可能在取消之後才到，不能留給下一次 captcha
                            CaptchaEvent.InteractionStarted -> isInteractive = siteKey != null
                            CaptchaEvent.InteractionEnded -> isInteractive = false
                            CaptchaEvent.RendererGone -> {
                                isInteractive = false
                                webViewGeneration++
                            }
                            CaptchaEvent.PageLoaded -> Unit // CaptchaWebView 自己用
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (siteKey != null && isInteractive) INTERACTIVE_HEIGHT else 0.dp)
                        // AndroidView 不會自己裁切，高度 0 時 WebView 的白底仍會蓋住登入表單
                        .clipToBounds(),
                )
            }
        }
        if (siteKey != null) {
            TextButton(onClick = { currentOnIntent(LoginIntent.CaptchaCancelled) }) {
                Text(stringResource(R.string.login_captcha_cancel))
            }
        }
    }
}

// Preview 裡沒有真的 WebView，停在 Starting
@Composable
private fun rememberWebViewStartupState(): WebViewStartupState {
    var startupState by remember { mutableStateOf(WebViewStartupState.Starting) }
    val context = LocalContext.current.applicationContext
    val isPreview = LocalInspectionMode.current
    LaunchedEffect(Unit) {
        if (!isPreview) {
            startUpWebView(context) {
                // 只收第一個結果
                if (startupState == WebViewStartupState.Starting) startupState = it
            }
        }
    }
    return startupState
}

// 在背景做 WebView 第一次載入的重活，避免卡住 main thread
private fun startUpWebView(context: Context, onFinished: (WebViewStartupState) -> Unit) {
    fun fail(error: Throwable) {
        Log.w(TAG, "WebView startup failed", error)
        onFinished(WebViewStartupState.Unavailable)
    }
    // library 在這個 executor 裡載入 provider，丟出的例外不會進 onError，不在這裡接就會 crash
    val executor = Executor { task ->
        Dispatchers.IO.asExecutor().execute {
            runCatchingWebViewFailure(task::run) { error ->
                Handler(Looper.getMainLooper()).post { fail(error) }
            }
        }
    }
    WebViewCompat.startUpWebView(
        context,
        WebViewStartUpConfig.Builder(executor).build(),
        object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
            override fun onResult(result: WebViewStartUpResult) = runCatchingWebViewFailure(
                block = {
                    val supported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                    if (!supported) Log.w(TAG, "WebView does not support WEB_MESSAGE_LISTENER")
                    onFinished(if (supported) WebViewStartupState.Ready else WebViewStartupState.Unavailable)
                },
                onFailure = ::fail,
            )

            override fun onError(error: WebViewStartupException) = fail(error)
        },
    )
}

/**
 * 執行 [block]，WebView provider 壞掉造成的例外交給 [onFailure]，不往外丟。
 *
 * @param block 會碰到 WebView provider 的工作。
 * @param onFailure 收到失敗原因，在呼叫 [block] 的同一個 thread。
 */
internal fun runCatchingWebViewFailure(block: () -> Unit, onFailure: (Throwable) -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        onFailure(e)
    } catch (e: LinkageError) {
        // provider 的 native library 或 class 載不進來是 Error；OOM 之類的其他 Error 照樣往外丟
        onFailure(e)
    }
}
