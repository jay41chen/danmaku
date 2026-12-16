package io.github.jay41chen.danmaku.data.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jay41chen.danmaku.data.BuildConfig
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.ServerApi
import io.github.jay41chen.danmaku.data.remote.TokenApi
import io.github.jay41chen.danmaku.data.remote.adapter.ApiResultCallAdapterFactory
import io.github.jay41chen.danmaku.data.remote.interceptor.AccessTokenInterceptor
import io.github.jay41chen.danmaku.data.remote.interceptor.UnauthorizedRetryInterceptor
import kotlinx.serialization.json.Json
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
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
    @UnauthClient
    fun provideTokenHttpClient(): OkHttpClient {
        return OkHttpClient.Builder().build()
    }

    // 主 client：一般 API 都走這個；interceptor 由外往內：UnauthorizedRetryInterceptor（401 → refresh → 重走內層）→ AccessTokenInterceptor（帶 token）；順序不能反；debug build 最內層再加 HttpLoggingInterceptor(BASIC)：每次實際送出的請求都印一行（含 query），不印 header/body，避免 log 到 token 和密碼
    @Provides
    @Singleton
    @ApiClient
    internal fun provideApiHttpClient(
        @UnauthClient base: OkHttpClient,
        unauthorizedRetryInterceptor: UnauthorizedRetryInterceptor,
        accessTokenInterceptor: AccessTokenInterceptor,
    ): OkHttpClient {
        return base.newBuilder()
            .addInterceptor(unauthorizedRetryInterceptor)
            .addInterceptor(accessTokenInterceptor)
            .apply {
                if (BuildConfig.DEBUG) {
                    addInterceptor(HttpLoggingInterceptor().apply {
                        level = HttpLoggingInterceptor.Level.BASIC
                    })
                }
            }
            // 要有自己的 Dispatcher：newBuilder() 會共用 token client 的 Dispatcher（同一 host 只有 5 個名額），
            // interceptor 在 runBlocking 裡等 /refresh 時佔著名額，/refresh 也要排同一組名額 → 並行 ≥5 個要 refresh 的請求會永久卡住（ADR 0025）。連線池共用沒問題
            .dispatcher(Dispatcher())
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
            // 讓 API 可以宣告成回傳 ApiResult（ADR 0026）
            .addCallAdapterFactory(ApiResultCallAdapterFactory())
            .build()
    }

    @Provides
    @Singleton
    internal fun provideAuthApi(@ApiClient retrofit: Retrofit): AuthApi {
        return retrofit.create(AuthApi::class.java)
    }

    @Provides
    @Singleton
    internal fun provideRoomApi(@ApiClient retrofit: Retrofit): RoomApi {
        return retrofit.create(RoomApi::class.java)
    }

    @Provides
    @Singleton
    internal fun provideMessageApi(@ApiClient retrofit: Retrofit): MessageApi {
        return retrofit.create(MessageApi::class.java)
    }

    @Provides
    @Singleton
    // 刻意走 @UnauthClient 不走 @ApiClient：/ping 不能帶任何 auth，和 web client 一致。
    // 若走 @ApiClient，AccessTokenInterceptor 會在 token 剩不到 60 秒或已過期時先呼叫 /refresh
    // （App 閒置超過 1 小時再開，正是主機在冷啟動的時候），讓每一輪 ping 的時間加倍，
    // 還可能撞上 server 15 秒 rotation grace 內的 refresh token 重複使用
    internal fun provideServerApi(@UnauthClient retrofit: Retrofit): ServerApi {
        return retrofit.create(ServerApi::class.java)
    }

    @Provides
    @Singleton
    @UnauthClient
    fun provideTokenRetrofit(
        @BaseUrl baseUrl: String,
        @UnauthClient okHttp: OkHttpClient,
        jsonConverter: Converter.Factory,
    ): Retrofit {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttp)
            .addConverterFactory(jsonConverter)
            // 讓 API 可以宣告成回傳 ApiResult（ADR 0026）
            .addCallAdapterFactory(ApiResultCallAdapterFactory())
            .build()
    }

    @Provides
    @Singleton
    internal fun provideTokenApi(@UnauthClient retrofit: Retrofit): TokenApi {
        return retrofit.create(TokenApi::class.java)
    }
}
