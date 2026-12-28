package io.github.jay41chen.danmaku.ui.login.captcha

import android.annotation.SuppressLint
import android.graphics.Color
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import io.github.jay41chen.danmaku.ui.R
import org.json.JSONObject

private const val TAG = "Captcha"

// Turnstile 只在 site key 允許的網域上執行，所以內建頁面要掛在網頁版的網域底下
private const val PAGE_ORIGIN = "https://jay41chen.github.io"
private const val PAGE_BASE_URL = "$PAGE_ORIGIN/danmaku/"

/**
 * 設定這個 WebView 並載入內建的 captcha 頁。呼叫後立刻返回，頁面載入完會收到 [CaptchaEvent.PageLoaded]。
 * 只能在裝置支援 WEB_MESSAGE_LISTENER 時呼叫。
 *
 * @param onEvent 頁面和 WebView 的事件，在 main thread 呼叫。
 */
@SuppressLint("SetJavaScriptEnabled", "RequiresFeature") // 支援與否由 LoginCaptcha 先檢查
fun WebView.loadCaptchaPage(onEvent: (CaptchaEvent) -> Unit) {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    // Turnstile 的 iframe 是 challenges.cloudflare.com，對這個頁面來說是第三方
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    setBackgroundColor(Color.TRANSPARENT) // 頁面畫出來之前不要閃白底

    // 要在載入頁面之前註冊，頁面裡才看得到 app 這個物件
    WebViewCompat.addWebMessageListener(this, "app", setOf(PAGE_ORIGIN)) { _, message, _, isMainFrame, _ ->
        val event = message.data?.takeIf { isMainFrame }?.let(::parseCaptchaEvent)
            ?: return@addWebMessageListener
        if (event is CaptchaEvent.Failed) Log.w(TAG, "captcha failed: ${event.code}")
        onEvent(event)
    }
    webViewClient = object : WebViewClient() {
        // 這個頁面不需要跳到任何地方（loadDataWithBaseURL 本身不會走這裡）
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onEvent(CaptchaEvent.RendererGone)
            return true // 回 false 的話整個 app 會被系統關掉
        }
    }

    val html = resources.openRawResource(R.raw.captcha).bufferedReader().use { it.readText() }
    loadDataWithBaseURL(PAGE_BASE_URL, html, "text/html", "utf-8", null)
}

/**
 * 告訴 captcha 頁現在要驗證哪個 site key。頁面還沒載入完時呼叫會沒有作用。
 *
 * @param siteKey 要驗證的 Turnstile site key；null 表示不用驗證了，移除 widget。
 */
fun WebView.setCaptchaSiteKey(siteKey: String?) {
    val argument = siteKey?.let(JSONObject::quote) ?: "null"
    evaluateJavascript("setSiteKey($argument)", null)
}
