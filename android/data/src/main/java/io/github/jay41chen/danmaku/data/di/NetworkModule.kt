package io.github.jay41chen.danmaku.data.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.RefreshApi
import io.github.jay41chen.danmaku.data.remote.interceptor.AccessTokenInterceptor
import io.github.jay41chen.danmaku.data.remote.interceptor.UnauthorizedRetryInterceptor
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Converter
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    private val JSON_MEDIA_TYPE = "application/json".toMediaType()

    @Provides
    @Singleton
    fun provideJson(): Json {
        return Json { ignoreUnknownKeys = true }
    }

    @Provides
    @Singleton
    @RefreshClient
    fun provideRefreshHttpClient(): OkHttpClient {
        return OkHttpClient.Builder().build()
    }

    // 主 client：一般 API 都走這個；interceptor 由外往內：UnauthorizedRetryInterceptor（401 → refresh → 重走內層）→ AccessTokenInterceptor（帶 token）；順序不能反
    @Provides
    @Singleton
    @ApiClient
    internal fun provideApiHttpClient(
        @RefreshClient base: OkHttpClient,
        unauthorizedRetryInterceptor: UnauthorizedRetryInterceptor,
        accessTokenInterceptor: AccessTokenInterceptor,
    ): OkHttpClient {
        return base.newBuilder()
            .addInterceptor(unauthorizedRetryInterceptor)
            .addInterceptor(accessTokenInterceptor)
            .build()
    }

    @Provides
    @Singleton
    fun provideConverter(json: Json): Converter.Factory {
        return json.asConverterFactory(JSON_MEDIA_TYPE)
    }

    @Provides
    @Singleton
    @ApiClient
    fun provideApiRetrofit(
        @BaseUrl baseUrl: String,
        @ApiClient okHttp: OkHttpClient,
        jsonConverter: Converter.Factory,
    ): Retrofit {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttp)
            .addConverterFactory(jsonConverter)
            .build()
    }

    @Provides
    @Singleton
    fun provideAuthApi(@ApiClient retrofit: Retrofit): AuthApi {
        return retrofit.create(AuthApi::class.java)
    }

    @Provides
    @Singleton
    @RefreshClient
    fun provideRefreshRetrofit(
        @BaseUrl baseUrl: String,
        @RefreshClient okHttp: OkHttpClient,
        jsonConverter: Converter.Factory,
    ): Retrofit {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttp)
            .addConverterFactory(jsonConverter)
            .build()
    }

    @Provides
    @Singleton
    internal fun provideRefreshApi(@RefreshClient retrofit: Retrofit): RefreshApi {
        return retrofit.create(RefreshApi::class.java)
    }
}
