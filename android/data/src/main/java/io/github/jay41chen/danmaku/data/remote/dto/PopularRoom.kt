package io.github.jay41chen.danmaku.data.remote.dto

import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class PopularRoomListResponse(
    @SerialName("rooms")
    val rooms: List<PopularRoomDto>
)

@Serializable
internal class PopularRoomDto(
    @SerialName("room_name")
    val roomName: String,
    @SerialName("public_id")
    val publicId: String,
    @SerialName("viewer_count")
    val viewerCount: Int
)

// DTO → domain 的轉換放在 data 層，domain 不知道 DTO
internal fun PopularRoomDto.toPopularRoom(): PopularRoom =
    PopularRoom(room = Room(publicId = publicId, name = roomName), viewerCount = viewerCount)
