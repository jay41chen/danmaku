package io.github.jay41chen.danmaku.data.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.local.DataStoreTokenLocalDataSource
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.repository.AuthRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.RoomRepositoryImpl
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DataModule {
    @Binds
    internal abstract fun bindAuthRepository(authRepo: AuthRepositoryImpl): AuthRepository

    // Home 與建立房間頁的 ViewModel 要拿到同一個 repository，invalidate() 才通知得到 Home 的 Pager；
    // 房間列表是公開資料，跟登入的使用者無關，所以生命週期就是整個 app
    @Binds
    @Singleton
    internal abstract fun bindRoomRepository(roomRepo: RoomRepositoryImpl): RoomRepository

    @Binds
    @Singleton
    internal abstract fun bindTokenLocalDataSource(impl: DataStoreTokenLocalDataSource): TokenLocalDataSource
}