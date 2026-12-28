package io.github.jay41chen.danmaku.domain.usecase

import io.github.jay41chen.danmaku.domain.repository.AppForegroundRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ObserveAppForegroundUseCaseTest {
    @Test
    fun run_emitsRepositoryForegroundValues() = runTest {
        val repo = object : AppForegroundRepository {
            override val isForeground: Flow<Boolean> = flowOf(true, false, true)
        }
        assertEquals(listOf(true, false, true), ObserveAppForegroundUseCase(repo).execute().toList())
    }
}
