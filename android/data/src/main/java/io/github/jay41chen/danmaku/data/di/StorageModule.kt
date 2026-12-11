package io.github.jay41chen.danmaku.data.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.local.AccountListSerializer
import io.github.jay41chen.danmaku.data.local.StoredAccount
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object StorageModule {
    // 整個 app 只能有一個帳號 DataStore：同一個檔案開兩個 instance，執行時會丟 IllegalStateException
    @Provides
    @Singleton
    internal fun provideAccountDataStore(@ApplicationContext context: Context): DataStore<List<StoredAccount>> =
        DataStoreFactory.create(
            serializer = AccountListSerializer,
            // 檔案損壞時當成沒有帳號（登出），不然每次開 app 都 crash
            corruptionHandler = ReplaceFileCorruptionHandler { emptyList() },
            produceFile = { File(context.filesDir, "datastore/accounts.json") },
        )
}
