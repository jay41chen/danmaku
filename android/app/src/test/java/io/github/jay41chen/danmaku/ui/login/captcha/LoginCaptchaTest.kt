package io.github.jay41chen.danmaku.ui.login.captcha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class LoginCaptchaTest {
    @Test
    fun webViewProviderFailuresAreReportedInsteadOfThrown() {
        listOf(IllegalStateException("disabled"), RuntimeException(), UnsatisfiedLinkError()).forEach { thrown ->
            val failures = mutableListOf<Throwable>()

            runCatchingWebViewFailure(block = { throw thrown }, onFailure = failures::add)

            assertEquals(1, failures.size)
            assertSame(thrown, failures.single())
        }
    }

    @Test
    fun otherErrorsStillPropagate() {
        assertThrows(OutOfMemoryError::class.java) {
            runCatchingWebViewFailure(block = { throw OutOfMemoryError() }, onFailure = {})
        }
    }
}
