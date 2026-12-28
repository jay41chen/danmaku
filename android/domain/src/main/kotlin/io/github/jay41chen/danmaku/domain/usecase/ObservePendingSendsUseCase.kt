package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// 觀察這間房、這個帳號還沒送達的待送紀錄（userId = null 時是空 list）
class ObservePendingSendsUseCase @Inject constructor(private val repo: MessageRepository) {
    fun execute(publicId: String, userId: Long?): Flow<List<PendingSend>> = repo.pendingSends(publicId, userId)
}
