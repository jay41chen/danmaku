package io.github.jay41chen.danmaku.ui.login.captcha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptchaEventTest {
    @Test
    fun `parses every message type`() {
        assertEquals(CaptchaEvent.PageLoaded, parseCaptchaEvent("""{"type":"page_loaded"}"""))
        assertEquals(CaptchaEvent.TokenReceived("t1"), parseCaptchaEvent("""{"type":"token","value":"t1"}"""))
        assertEquals(CaptchaEvent.Failed("110200"), parseCaptchaEvent("""{"type":"failed","value":"110200"}"""))
        assertEquals(CaptchaEvent.InteractionStarted, parseCaptchaEvent("""{"type":"interaction_started"}"""))
        assertEquals(CaptchaEvent.InteractionEnded, parseCaptchaEvent("""{"type":"interaction_ended"}"""))
    }

    @Test
    fun `unknown or broken messages are null`() {
        listOf(
            "",
            "token",
            "{",
            "[]",
            "null",
            "{}",
            """{"type":"other"}""",
            """{"type":1}""",
            """{"type":"token"}""",
            """{"type":"token","value":""}""",
            """{"type":"token","value":null}""",
            """{"type":"token","value":{}}""",
            """{"type":"failed","value":110200}""",
        ).forEach { assertNull(it, parseCaptchaEvent(it)) }
    }

    @Test
    fun `token is not printed`() {
        assertEquals("TokenReceived(token=***)", CaptchaEvent.TokenReceived("secret").toString())
    }
}
