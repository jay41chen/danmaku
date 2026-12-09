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
        // resync 後重抓歷史的延遲：固定 2.5 秒是為了把 Redis 恢復後約 2.5 秒內每個 viewer 會收到的約 3 次 resync 合併成一次
        // （web M10d 實測 p95 約 2.3 秒，見 client/src/realtime/connection.ts:21-29）；再加隨機 0–2 秒，讓同一間房的 viewer 不要同時打 GET
        resyncDelayMillis = { 2_500L + Random.nextLong(2_000) },
        joinTimeoutMillis = 5_000,
    )
}
