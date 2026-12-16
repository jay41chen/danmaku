package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.domain.model.Message
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Test

class RealtimeFramesTest {

    private val json = Json { ignoreUnknownKeys = true }

    // 比較解析後的 JSON，不比字串，免得被欄位順序影響
    private fun parse(text: String): JsonElement = json.parseToJsonElement(text)

    @Test
    fun encode_auth_producesEnvelopeWithToken() {
        val text = ClientFrame.Auth("tok-1").encode(json)
        assertEquals(parse("""{"type":"auth","payload":{"token":"tok-1"}}"""), parse(text))
    }

    @Test
    fun encode_join_producesEnvelopeWithRoom() {
        val text = ClientFrame.Join("room-1").encode(json)
        assertEquals(parse("""{"type":"join","payload":{"room":"room-1"}}"""), parse(text))
    }

    @Test
    fun encode_leave_producesEnvelopeWithoutPayload() {
        val text = ClientFrame.Leave.encode(json)
        assertEquals(parse("""{"type":"leave"}"""), parse(text))
    }

    @Test
    fun authToString_doesNotContainToken() {
        assertFalse(ClientFrame.Auth("secret-token").toString().contains("secret-token"))
    }

    @Test
    fun decode_message_returnsNewMessage() {
        val text = """{"type":"message","payload":{"id":7,"user_id":3,"username":"amy","content":"hi","created_at":"2026-12-01T00:00:00Z"}}"""
        assertEquals(
            ServerFrame.NewMessage(Message(id = 7, userId = 3, username = "amy", content = "hi")),
            decodeServerFrame(json, text),
        )
    }

    // 帶 idempotency_key 的 message frame：key 進 domain Message
    @Test
    fun decode_messageWithIdempotencyKey_carriesKey() {
        val text = """{"type":"message","payload":{"id":7,"user_id":3,"username":"amy","content":"hi","idempotency_key":"k-1"}}"""
        assertEquals(
            ServerFrame.NewMessage(Message(id = 7, userId = 3, username = "amy", content = "hi", idempotencyKey = "k-1")),
            decodeServerFrame(json, text),
        )
    }

    // 沒帶 key 的 frame：idempotencyKey 為 null（已由上面 decode_message_returnsNewMessage 涵蓋預設值，這裡明確檢查）
    @Test
    fun decode_messageWithoutIdempotencyKey_isNull() {
        val text = """{"type":"message","payload":{"id":7,"user_id":3,"username":"amy","content":"hi"}}"""
        assertEquals(null, (decodeServerFrame(json, text) as ServerFrame.NewMessage).message.idempotencyKey)
    }

    @Test
    fun decode_messageWithNullUser_returnsNewMessageWithNulls() {
        val text = """{"type":"message","payload":{"id":8,"user_id":null,"username":null,"content":"anon"}}"""
        assertEquals(
            ServerFrame.NewMessage(Message(id = 8, userId = null, username = null, content = "anon")),
            decodeServerFrame(json, text),
        )
    }

    @Test
    fun decode_userHidden_returnsUserHidden() {
        assertEquals(
            ServerFrame.UserHidden(42),
            decodeServerFrame(json, """{"type":"user_hidden","payload":{"user_id":42}}"""),
        )
    }

    @Test
    fun decode_joinOk_returnsJoinOk() {
        assertEquals(
            ServerFrame.JoinOk("r1"),
            decodeServerFrame(json, """{"type":"join_ok","payload":{"room":"r1"}}"""),
        )
    }

    @Test
    fun decode_leaveOk_returnsLeaveOk() {
        assertEquals(
            ServerFrame.LeaveOk("r1"),
            decodeServerFrame(json, """{"type":"leave_ok","payload":{"room":"r1"}}"""),
        )
    }

    @Test
    fun decode_authOk_returnsAuthOkIgnoringPayload() {
        assertEquals(
            ServerFrame.AuthOk,
            decodeServerFrame(json, """{"type":"auth_ok","payload":{"user":{"id":1},"expires_in":900}}"""),
        )
    }

    @Test
    fun decode_resync_returnsResync() {
        assertEquals(
            ServerFrame.Resync("r1"),
            decodeServerFrame(json, """{"type":"resync","payload":{"room":"r1"}}"""),
        )
    }

    @Test
    fun decode_error_returnsErrorWithCode() {
        assertEquals(
            ServerFrame.Error("unauthorized"),
            decodeServerFrame(json, """{"type":"error","payload":{"code":"unauthorized","message":"nope"}}"""),
        )
    }

    @Test
    fun decode_presenceAndPong_returnOther() {
        assertEquals(ServerFrame.Other("presence"), decodeServerFrame(json, """{"type":"presence","payload":{"count":3}}"""))
        assertEquals(ServerFrame.Other("pong"), decodeServerFrame(json, """{"type":"pong"}"""))
    }

    @Test
    fun decode_unknownType_returnsOther() {
        assertEquals(ServerFrame.Other("brand_new"), decodeServerFrame(json, """{"type":"brand_new","payload":1}"""))
    }

    @Test
    fun decode_invalidJson_returnsNull() {
        assertNull(decodeServerFrame(json, "not json {"))
    }

    @Test
    fun decode_missingType_returnsNull() {
        assertNull(decodeServerFrame(json, """{"payload":{"room":"r1"}}"""))
    }

    @Test
    fun decode_userHiddenWithBadPayload_returnsNull() {
        assertNull(decodeServerFrame(json, """{"type":"user_hidden","payload":{"user_id":"abc"}}"""))
        assertNull(decodeServerFrame(json, """{"type":"user_hidden","payload":{}}"""))
        assertNull(decodeServerFrame(json, """{"type":"user_hidden"}"""))
    }
}
