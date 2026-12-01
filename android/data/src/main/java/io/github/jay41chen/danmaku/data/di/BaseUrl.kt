package io.github.jay41chen.danmaku.data.di

import javax.inject.Qualifier

// 標記「這個 String 是 API 的 base URL」：Hilt 靠型別找依賴，光看 String 分不出是哪一個
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class BaseUrl