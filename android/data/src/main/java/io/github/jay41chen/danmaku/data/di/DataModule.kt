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

    // 房間列表是公開資料，跟登入的使用者無關，所以生命週期就是整個 app；
    // Home 與建房頁共用同一個 PagingSource factory 是由 RoomListPagingDataSource 的 @Singleton 保證，不靠這裡
    @Binds
    @Singleton
    internal abstract fun bindRoomRepository(roomRepo: RoomRepositoryImpl): RoomRepository

    @Binds
    @Singleton
    internal abstract fun bindTokenLocalDataSource(impl: DataStoreTokenLocalDataSource): TokenLocalDataSource
}