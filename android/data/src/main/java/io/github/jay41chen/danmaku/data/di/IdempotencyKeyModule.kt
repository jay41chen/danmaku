package io.github.jay41chen.danmaku.data.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.UUID

// 產生 Idempotency-Key；注入而不是直接呼叫 UUID.randomUUID()，test 才能給固定值（同 Clock 的做法）
internal fun interface IdempotencyKeyGenerator {
    fun newKey(): String
}

@Module
@InstallIn(SingletonComponent::class)
object IdempotencyKeyModule {
    @Provides
    internal fun provideIdempotencyKeyGenerator(): IdempotencyKeyGenerator =
        IdempotencyKeyGenerator { UUID.randomUUID().toString() }
}
