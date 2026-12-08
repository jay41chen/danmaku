package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.domain.model.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextConfirmedRoomTest {

    private val message = Message(id = 1, userId = 2, username = "amy", content = "hi")

    @Test
    fun joinOk_setsRoom() {
        assertEquals("B", nextConfirmedRoom("A", ServerFrame.JoinOk("B")))
        assertEquals("A", nextConfirmedRoom(null, ServerFrame.JoinOk("A")))
    }

    @Test
    fun leaveOk_clearsRoom() {
        assertNull(nextConfirmedRoom("A", ServerFrame.LeaveOk("A")))
    }

    @Test
    fun newMessage_keepsCurrent() {
        assertEquals("A", nextConfirmedRoom("A", ServerFrame.NewMessage(message)))
    }

    @Test
    fun resync_keepsCurrent() {
        assertEquals("A", nextConfirmedRoom("A", ServerFrame.Resync("A")))
    }

    @Test
    fun userHidden_keepsCurrent() {
        assertEquals("A", nextConfirmedRoom("A", ServerFrame.UserHidden(5)))
    }

    @Test
    fun nullAndNewMessage_staysNull() {
        assertNull(nextConfirmedRoom(null, ServerFrame.NewMessage(message)))
    }
}
