package io.github.jay41chen.danmaku.data.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.local.DataStoreAccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.AccountLocalDataSource
import io.github.jay41chen.danmaku.data.local.InMemoryPendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.realtime.AppForegroundSource
import io.github.jay41chen.danmaku.data.remote.realtime.ProcessLifecycleForegroundSource
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeManager
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.repository.AuthRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.MessageRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.RoomRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.ServerRepositoryImpl
import io.github.jay41chen.danmaku.data.repository.UserRepositoryImpl
import io.github.jay41chen.danmaku.domain.repository.AppForegroundRepository
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import io.github.jay41chen.danmaku.domain.repository.ServerRepository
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

    // 必須 @Singleton：send() 與 roomMessages() 要共用同一條 sentEvents 管道；
    // 沒有 @Singleton 的話，send 會送進另一個 instance 的管道，訊息永遠不會出現在 list；單元測試測不出少了 @Singleton
    @Binds
    @Singleton
    internal abstract fun bindMessageRepository(impl: MessageRepositoryImpl): MessageRepository

    @Binds
    @Singleton
    internal abstract fun bindAccountLocalDataSource(impl: DataStoreAccountLocalDataSource): AccountLocalDataSource

    // 待送紀錄是全 app 唯一的一份；之後換成 Room 只改這一行
    @Binds
    @Singleton
    internal abstract fun bindPendingSendLocalDataSource(impl: InMemoryPendingSendLocalDataSource): PendingSendLocalDataSource

    // 目前使用中帳號是全 app 共用的單一來源，改成 @Singleton，讓所有畫面共用同一個 instance
    @Binds
    @Singleton
    internal abstract fun bindUserRepository(impl: UserRepositoryImpl): UserRepository

    // MessageRepositoryImpl 只依賴 RoomEventSource 介面（測試可換假的）；實作是全 app 共用的 RealtimeManager（它自己已是 @Singleton）
    @Binds
    internal abstract fun bindRoomEventSource(impl: RealtimeManager): RoomEventSource

    // RealtimeManager 靠它知道 app 在前景還是背景；測試換成假的
    @Binds
    internal abstract fun bindAppForegroundSource(impl: ProcessLifecycleForegroundSource): AppForegroundSource

    // 同一個實作也以 domain 介面提供給 app 層（WakeGate 判斷回到前景）；domain 介面是另一個型別，需要自己的 binding；實作沒有狀態，各自產生一個 instance 也沒關係
    @Binds
    internal abstract fun bindAppForegroundRepository(impl: ProcessLifecycleForegroundSource): AppForegroundRepository

    // 啟動閘門（WakeGate）用的 /ping；無狀態，不需要 @Singleton
    @Binds
    internal abstract fun bindServerRepository(impl: ServerRepositoryImpl): ServerRepository
}
