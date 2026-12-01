package io.github.jay41chen.danmaku.data.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.local.InMemoryTokenLocalDataSource
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.repository.AuthRepositoryImpl
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DataModule {
    @Binds
    internal abstract fun bindAuthRepository(authRepo: AuthRepositoryImpl): AuthRepository

    @Binds
    @Singleton
    internal abstract fun bindTokenLocalDataSource(impl: InMemoryTokenLocalDataSource): TokenLocalDataSource
}