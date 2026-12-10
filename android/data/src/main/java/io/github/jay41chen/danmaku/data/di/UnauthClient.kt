package io.github.jay41chen.danmaku.data.di

import javax.inject.Qualifier

// 標記「完全沒有 auth interceptor / authenticator」的 OkHttpClient / Retrofit：不帶 Bearer、不主動 refresh、401 也不重試；
// 給 /refresh、/logout、/ping 用，也給 RealtimeManager 的 WebSocket 用（它用 newBuilder() 加 pingInterval 建 wsClient；WebSocket 不走 interceptor，token 改在 auth frame 裡送）。/refresh 和 /logout 不能走 auth interceptor，否則會遞迴進 refresh（見 ADR 0025）；
// /ping 也不能觸發 refresh，server 冷啟動時不該因此打 refresh。
// 2026-12-10 由舊名改名：舊名讓人以為它在處理 token，其實它完全不碰 token。
// 為什麼分開：主 client 的 interceptor 要用 TokenSessionManager，而 TokenSessionManager 又要打 API，用同一個 client 會變成 DI 循環；
// 而且 /refresh 回 401 時若又走 refresh 會在 Mutex 裡重入而死鎖
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class UnauthClient
