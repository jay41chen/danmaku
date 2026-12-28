package io.github.jay41chen.danmaku.ui.login.captcha

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** captcha 頁（res/raw/captcha.html）和它的 WebView 回報給 app 的事件。 */
sealed interface CaptchaEvent {
    // 頁面載入完成，之後才收得到 siteKey
    data object PageLoaded : CaptchaEvent

    data class TokenReceived(val token: String) : CaptchaEvent {
        // 不印 token，避免跟著 log 或錯誤訊息流出去
        override fun toString(): String = "TokenReceived(token=***)"
    }

    data class Failed(val code: String) : CaptchaEvent

    // Cloudflare 需要使用者點選
    data object InteractionStarted : CaptchaEvent

    // 不需要點了，或互動中遇到可重試的錯誤
    data object InteractionEnded : CaptchaEvent

    // WebView 的 renderer process 沒了，這個 WebView 不能再用
    data object RendererGone : CaptchaEvent
}

/**
 * 把 captcha 頁傳來的 `{"type": ..., "value": ...}` 轉成事件。
 *
 * @param message 頁面用 postMessage 傳來的字串。
 * @return 對應的事件；格式不對或不認得的 type 是 null。
 */
fun parseCaptchaEvent(message: String): CaptchaEvent? {
    val json = try {
        Json.parseToJsonElement(message) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null

    fun string(name: String): String? =
        (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    return when (string("type")) {
        "page_loaded" -> CaptchaEvent.PageLoaded
        "token" -> string("value")?.let(CaptchaEvent::TokenReceived)
        "failed" -> string("value")?.let(CaptchaEvent::Failed)
        "interaction_started" -> CaptchaEvent.InteractionStarted
        "interaction_ended" -> CaptchaEvent.InteractionEnded
        else -> null
    }
}
