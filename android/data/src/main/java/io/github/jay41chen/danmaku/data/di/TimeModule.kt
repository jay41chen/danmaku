package io.github.jay41chen.danmaku.data.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.Clock
import javax.inject.Singleton

// 提供「現在時間」：code 裡不直接呼叫 System.currentTimeMillis()，test 才能換成 Clock.fixed 控制時間
@Module
@InstallIn(SingletonComponent::class)
object TimeModule {
    @Provides
    @Singleton
    fun provideClock(): Clock = Clock.systemUTC()
}
