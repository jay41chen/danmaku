package io.github.jay41chen.danmaku.data.remote.realtime

import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.domain.model.Message
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

// client → server 的 frame；每個都包成 {"type": ..., "payload": ...} 送出
internal sealed interface ClientFrame {
    // 不用 data class：data class 的 toString 會把 token 印出來，token 不能進 log
    class Auth(val token: String) : ClientFrame {
        override fun toString(): String = "Auth(token=***)"
    }

    data class Join(val room: String) : ClientFrame

    data object Leave : ClientFrame
}

internal fun ClientFrame.encode(json: Json): String {
    val frame = when (this) {
        is ClientFrame.Auth -> envelope("auth", buildJsonObject { put("token", token) })
        is ClientFrame.Join -> envelope("join", buildJsonObject { put("room", room) })
        ClientFrame.Leave -> envelope("leave", null)
    }
    return json.encodeToString(JsonObject.serializer(), frame)
}

private fun envelope(type: String, payload: JsonElement?): JsonObject = buildJsonObject {
    put("type", type)
    // leave 沒有 payload：整個欄位不送
    if (payload != null) put("payload", payload)
}

// server → client 的 frame
internal sealed interface ServerFrame {
    // 不叫 Message：避免跟 domain 的 Message 撞名
    data class NewMessage(val message: Message) : ServerFrame

    data class UserHidden(val userId: Long) : ServerFrame

    data class JoinOk(val room: String) : ServerFrame

    data class LeaveOk(val room: String) : ServerFrame

    // auth_ok 的內容（user、expires_in）目前用不到，不解析
    data object AuthOk : ServerFrame

    data class Resync(val room: String) : ServerFrame

    data class Error(val code: String) : ServerFrame

    // 目前用不到的類型（presence、pong）和沒看過的類型
    data class Other(val type: String) : ServerFrame
}

@Serializable
private class Envelope(
    @SerialName("type")
    val type: String,
    @SerialName("payload")
    val payload: JsonElement? = null,
)

/**
 * 把 server 傳來的一段文字解成 [ServerFrame]。
 *
 * @return 解不出來（不是 JSON、沒有 type、payload 跟類型對不上）回 null，不會丟例外；呼叫端略過這個 frame 即可。
 */
internal fun decodeServerFrame(json: Json, text: String): ServerFrame? = try {
    val envelope = json.decodeFromString(Envelope.serializer(), text)
    // 沒有 payload 或 payload 是 null 時當作空物件，下面取欄位會失敗而回 null
    val payload = envelope.payload?.takeIf { it !is JsonNull }
    when (envelope.type) {
        "message" -> ServerFrame.NewMessage(
            json.decodeFromJsonElement(MessageDto.serializer(), payload!!).toMessage(),
        )
        "user_hidden" -> ServerFrame.UserHidden(payload!!.jsonObject.getValue("user_id").jsonPrimitive.long)
        "join_ok" -> ServerFrame.JoinOk(payload!!.stringField("room"))
        "leave_ok" -> ServerFrame.LeaveOk(payload!!.stringField("room"))
        "auth_ok" -> ServerFrame.AuthOk
        "resync" -> ServerFrame.Resync(payload!!.stringField("room"))
        "error" -> ServerFrame.Error(payload!!.stringField("code"))
        else -> ServerFrame.Other(envelope.type)
    }
} catch (e: Exception) {
    // 壞 JSON、欄位型別不對、缺欄位（含上面的 !!）都落到這裡
    null
}

private fun JsonElement.stringField(name: String): String {
    val value = jsonObject.getValue(name).jsonPrimitive
    // "room": 123 這種數字不算字串
    require(value.isString) { "$name is not a string" }
    return value.content
}
