package io.github.jay41chen.danmaku.data.di

import javax.inject.Qualifier

// 標記「沒有任何 auth interceptor / authenticator」的 OkHttpClient / Retrofit，跟主 client 分開；給 /refresh 和 /logout 用
// 為什麼分開：主 client 的 interceptor 要用 TokenSessionManager，而 TokenSessionManager 又要打 API，用同一個 client 會變成 DI 循環；
// 而且 /refresh 回 401 時若又走 refresh 會在 Mutex 裡重入而死鎖
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TokenClient
