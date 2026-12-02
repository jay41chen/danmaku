package io.github.jay41chen.danmaku.data.di

import javax.inject.Qualifier

// 標記一般 API 用的 OkHttpClient / Retrofit（有 UnauthorizedRetryInterceptor + AccessTokenInterceptor）；跟 @RefreshClient 對稱，注入時一定要選一個
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApiClient
