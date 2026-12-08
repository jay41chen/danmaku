package io.github.jay41chen.danmaku.data.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.local.DataStoreTokenLocalDataSource
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.repository.AuthRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.MessageRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.RoomRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.UserRepositoryImpl
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import io.github.jay41chen.danmaku.domain.repository.UserRepository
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

    // 訊息歷史與發送是無狀態的呼叫，沒有要共用的快取，生命週期跟 RoomRepository 一樣取整個 app
    @Binds
    @Singleton
    internal abstract fun bindMessageRepository(impl: MessageRepositoryImpl): MessageRepository

    @Binds
    @Singleton
    internal abstract fun bindTokenLocalDataSource(impl: DataStoreTokenLocalDataSource): TokenLocalDataSource

    // 目前登入者是全 app 共用的單一來源，必須 @Singleton，否則每個畫面各打一次 /me
    @Binds
    @Singleton
    internal abstract fun bindUserRepository(impl: UserRepositoryImpl): UserRepository
}
