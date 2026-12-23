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
        // 離開房間後很快進另一間的經驗值；代價是離開房間後 socket 最多多開 5 秒、不在任何房間
        roomSwitchGraceMillis = 5_000L,
        // resync 後重抓歷史的延遲：每個新 resync 都重新計時，所以是在「最後一個 resync」之後 2.5–4.5 秒才抓
        // 固定 2.5 秒要比一波 resync 裡「相鄰兩次」的間隔長，這波才會合併成一次 GET；ADR 0021 實測同一個 viewer 第一個到最後一個 resync 相隔 p95 2.3 秒、最大 2.5 秒，所以相鄰間隔一定更小
        // 隨機 0–2 秒讓同一間房的 viewer 不要同時打 GET
        // 取捨：如果 resync 持續比固定延遲更密（例如 Redis 一直抖動），抓取會一直被往後延（已知問題）
        resyncDelayMillis = { 2_500L + Random.nextLong(2_000) },
        // 429 重抓歷史、房間資料時，Retry-After 之外再隨機多等 0–1 秒：Retry-After 是進位後的整數秒，不加的話同一個 IP 後面的人會同時重打
        rateLimitJitterMillis = { Random.nextLong(1_001) },
        joinTimeoutMillis = 5_000,
    )
}
