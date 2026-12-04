package io.github.jay41chen.danmaku.domain.model

import java.time.Instant

// 單一房間的詳細資料：基本資料（room）加上房主與建立時間
data class RoomDetail(val room: Room, val ownerUsername: String, val createdAt: Instant)
