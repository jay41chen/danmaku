package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

// 在指定房間以 ownerUserId 這個帳號發送一則訊息（建立待送紀錄後馬上返回，結果由待送 list 與訊息 list 反映）
class SendMessageUseCase @Inject constructor(private val repo: MessageRepository) {
    suspend fun execute(publicId: String, content: String, ownerUserId: Long) {
        repo.send(publicId, content, ownerUserId)
    }
}
