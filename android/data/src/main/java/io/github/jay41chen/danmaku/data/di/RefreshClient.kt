package io.github.jay41chen.danmaku.data.di

import javax.inject.Qualifier

// 標記「換 token 專用、沒有 interceptor / authenticator」的 OkHttpClient / Retrofit，跟主 client 分開
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RefreshClient
