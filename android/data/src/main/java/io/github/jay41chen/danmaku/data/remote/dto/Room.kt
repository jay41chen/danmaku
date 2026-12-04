package io.github.jay41chen.danmaku.data.remote.dto

import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class RoomListResponse(
    @SerialName("rooms")
    val rooms: List<RoomDto>,
    // 沒有下一頁時 server 會省略這個欄位
    @SerialName("next_page_token")
    val nextPageToken: String? = null
)

@Serializable
class RoomDto(
    @SerialName("room_name")
    val roomName: String,
    @SerialName("public_id")
    val publicId: String
)

// DTO → domain 的轉換放在 data 層，domain 不知道 DTO
fun RoomDto.toRoom(): Room = Room(publicId = publicId, name = roomName)
