package io.github.jay41chen.danmaku.data.remote.realtime

import kotlinx.coroutines.flow.Flow

// 某一間房的 WebSocket 事件來源；抽成 interface 是為了讓測試可以換成假的，不用真的開連線
internal interface RoomEventSource {
    fun roomEvents(publicId: String): Flow<ServerFrame>
}
