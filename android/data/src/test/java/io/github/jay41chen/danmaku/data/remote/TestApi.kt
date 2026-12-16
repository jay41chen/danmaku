package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.adapter.ApiResultCallAdapterFactory
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

// 完整的 login 200 response body，測試直接拿來用
internal const val LOGIN_200_JSON =
    """{"access_token":"access-abc","token_type":"Bearer","expires_in":900,"refresh_token":"refresh-xyz","user":{"id":1,"username":"Jay"}}"""

// 建立指向假 server 的 AuthApi，讓測試走真的 Retrofit + 序列化流程。
// Json 目前刻意維持預設值，先不加任何設定。
internal fun createAuthApi(baseUrl: HttpUrl): AuthApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json {
            ignoreUnknownKeys = true
        }.asConverterFactory("application/json".toMediaType()))
        // 讓 API 可以宣告成回傳 ApiResult
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(AuthApi::class.java)

// 建立指向假 server 的 TokenApi（和 NetworkModule 同一種 converter）
internal fun createTokenApi(baseUrl: HttpUrl): TokenApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json {
            ignoreUnknownKeys = true
        }.asConverterFactory("application/json".toMediaType()))
        // 讓 API 可以宣告成回傳 ApiResult
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(TokenApi::class.java)

// 建立指向假 server 的 RoomApi（和 NetworkModule 同一種 converter）
internal fun createRoomApi(baseUrl: HttpUrl): RoomApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json {
            ignoreUnknownKeys = true
        }.asConverterFactory("application/json".toMediaType()))
        // 讓 API 可以宣告成回傳 ApiResult
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(RoomApi::class.java)

// 建立指向假 server 的 ServerApi（和 NetworkModule 同一種 converter）
internal fun createServerApi(baseUrl: HttpUrl): ServerApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(Json {
            ignoreUnknownKeys = true
        }.asConverterFactory("application/json".toMediaType()))
        // 讓 API 可以宣告成回傳 ApiResult
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(ServerApi::class.java)

// 建立指向假 server 的 MessageApi（和 NetworkModule 同一種 converter）
// client：要攔 request 檢查 tag 時傳入帶 interceptor 的 client
internal fun createMessageApi(baseUrl: HttpUrl, client: OkHttpClient = OkHttpClient()): MessageApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(client)
        .addConverterFactory(Json {
            ignoreUnknownKeys = true
        }.asConverterFactory("application/json".toMediaType()))
        // 讓 API 可以宣告成回傳 ApiResult
        .addCallAdapterFactory(ApiResultCallAdapterFactory())
        .build()
        .create(MessageApi::class.java)
