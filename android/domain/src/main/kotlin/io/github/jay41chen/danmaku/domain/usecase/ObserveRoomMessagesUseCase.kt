package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 依 publicId 觀察房間的訊息 list（歷史 + 自己送出的），list 變動就再 emit 一次
class ObserveRoomMessagesUseCase @Inject constructor(private val repo: MessageRepository) {
    fun run(publicId: String): Flow<RoomMessagesResult> {
        return repo.roomMessages(publicId)
    }
}
