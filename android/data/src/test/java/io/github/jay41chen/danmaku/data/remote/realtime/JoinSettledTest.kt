package io.github.jay41chen.danmaku.data.remote.realtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JoinSettledTest {

    private fun sent(requested: String?) = SocketState(sentToken = null, requestedRoom = requested)

    @Test
    fun requestedNull_settled() = assertTrue(joinSettled(sent(null), "B", null))

    @Test
    fun requestedEqualsConfirmed_settled() = assertTrue(joinSettled(sent("C"), "C", null))

    @Test
    fun requestedEqualsRejected_settled() = assertTrue(joinSettled(sent("C"), null, "C"))

    @Test
    fun requestedNotConfirmed_notSettled() = assertFalse(joinSettled(sent("C"), null, null))

    @Test
    fun droppedLeave_confirmedOtherRoom_notSettled() = assertFalse(joinSettled(sent("C"), "B", null))

    @Test
    fun rejectedOtherRoom_stillNotSettled() = assertFalse(joinSettled(sent("C"), "B", "B"))
}
