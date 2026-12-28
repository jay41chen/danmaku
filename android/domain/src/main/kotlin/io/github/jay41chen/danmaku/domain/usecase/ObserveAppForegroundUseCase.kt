package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AppForegroundRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

// app 在前景還是背景的 Flow；WakeGate 用它判斷「回到前景」
class ObserveAppForegroundUseCase @Inject constructor(private val repo: AppForegroundRepository) {
    fun execute(): Flow<Boolean> {
        return repo.isForeground
    }
}
