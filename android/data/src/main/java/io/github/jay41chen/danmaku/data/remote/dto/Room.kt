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

@Serializable
class RoomDetailDto(
    @SerialName("public_id")
    val publicId: String,
    @SerialName("room_name")
    val roomName: String,
    @SerialName("owner_username")
    val ownerUsername: String,
    // RFC3339Nano，結尾可能是 Z 或 +08:00 之類的 offset；解析放在 repository
    @SerialName("created_at")
    val createdAt: String
)

// POST /rooms 的 request body
@Serializable
class CreateRoomRequest(
    @SerialName("room_name")
    val roomName: String
)
