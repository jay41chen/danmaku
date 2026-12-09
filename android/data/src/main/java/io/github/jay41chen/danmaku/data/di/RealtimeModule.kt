package io.github.jay41chen.danmaku.data.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.data.remote.realtime.equalJitter
import kotlin.random.Random

@Module
@InstallIn(SingletonComponent::class)
internal object RealtimeModule {
    // 正式值：重連等待 1 秒起跳、上限 32 秒（跟 web client 一致）；進背景 5 秒寬限後才關連線（實際約 5 秒 + 0.7 秒：ProcessLifecycleOwner 自己會把 ON_STOP 延後約 700 ms，轉螢幕才不算進背景）
    @Provides
    fun provideRealtimeConfig(): RealtimeConfig = RealtimeConfig(
        backoff = { attempt -> equalJitter(attempt, 1_000, 32_000, Random.nextDouble()) },
        backgroundGraceMillis = 5_000,
    )
}
