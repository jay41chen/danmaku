package io.github.jay41chen.danmaku.data.remote.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ReconcileTest {

    private fun send(frames: List<ClientFrame>, next: SocketState) = ReconcilePlan.Send(frames, next)

    @Test
    fun guestNoRoom_sendsNothing_stateUnchanged() {
        val plan = reconcile(DesiredState(null, null), SocketState(null, null))
        assertEquals(send(emptyList(), SocketState(null, null)), plan)
    }

    @Test
    fun guestWithRoom_sendsJoin() {
        val plan = reconcile(DesiredState(null, "A"), SocketState(null, null))
        assertEquals(send(listOf(ClientFrame.Join("A")), SocketState(null, "A")), plan)
    }

    @Test
    fun loggedInFreshSocketWithRoom_sendsAuthThenJoin() {
        val plan = reconcile(DesiredState("t1", "A"), SocketState(null, null))
        assertEquals(
            listOf("Auth", "Join"),
            (plan as ReconcilePlan.Send).frames.map { it::class.simpleName },
        )
        assertEquals(ClientFrame.Join("A"), plan.frames[1])
        assertEquals(SocketState("t1", "A"), plan.next)
    }

    @Test
    fun tokenChangedSameRoom_sendsAuthOnly() {
        val plan = reconcile(DesiredState("t2", "A"), SocketState("t1", "A")) as ReconcilePlan.Send
        assertEquals(1, plan.frames.size)
        assertEquals("t2", (plan.frames[0] as ClientFrame.Auth).token)
        assertEquals(SocketState("t2", "A"), plan.next)
    }

    @Test
    fun nothingChanged_sendsNothing() {
        val plan = reconcile(DesiredState("t1", "A"), SocketState("t1", "A"))
        assertEquals(send(emptyList(), SocketState("t1", "A")), plan)
    }

    @Test
    fun roomAToB_sendsLeaveThenJoin() {
        val plan = reconcile(DesiredState(null, "B"), SocketState(null, "A"))
        assertEquals(send(listOf(ClientFrame.Leave, ClientFrame.Join("B")), SocketState(null, "B")), plan)
    }

    @Test
    fun roomAToNull_sendsLeave() {
        val plan = reconcile(DesiredState(null, null), SocketState(null, "A"))
        assertEquals(send(listOf(ClientFrame.Leave), SocketState(null, null)), plan)
    }

    @Test
    fun loggedOut_reconnects() {
        assertEquals(ReconcilePlan.Reconnect, reconcile(DesiredState(null, "A"), SocketState("t1", "A")))
    }

    @Test
    fun loggedOutAndRoomChanged_stillReconnects() {
        assertEquals(ReconcilePlan.Reconnect, reconcile(DesiredState(null, "B"), SocketState("t1", "A")))
    }

    @Test
    fun guestRoomChange_doesNotReconnect() {
        assertFalse(reconcile(DesiredState(null, "B"), SocketState(null, "A")) is ReconcilePlan.Reconnect)
    }

    @Test
    fun toString_doesNotContainToken() {
        assertFalse(DesiredState("secret-token", "A").toString().contains("secret-token"))
        assertFalse(SocketState("secret-token", "A").toString().contains("secret-token"))
    }
}
