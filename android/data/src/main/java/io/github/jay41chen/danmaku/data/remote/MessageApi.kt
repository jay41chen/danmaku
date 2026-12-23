package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Tag

internal interface MessageApi {
    // 房間最近的訊息（最多 100 則、新的在前），不需登入；房間不存在時 server 回 404 + room_not_found
    // beforeId 不是 null 時只回 id 比它小的那一頁（?before=）；null 時不帶這個參數
    // 回傳整個 Response 是為了讀 Has-More header（"true" / "false"：有沒有比這一頁更舊的；舊版 server 沒有這個 header）
    @GET("rooms/{public_id}/messages")
    suspend fun history(
        @Path("public_id") publicId: String,
        @Query("before") beforeId: Long?,
    ): ApiResult<Response<List<MessageDto>>>

    // 發送訊息，需要登入；idempotencyKey 放在 Idempotency-Key header，同一個 key 重送只會建立一則（回傳最初那則）；201 回傳該則訊息，400 帶 content_* 錯誤碼，404 為 room_not_found；
    // accountTag 掛在 request 上（Retrofit 的 @Tag，key 是 AccountTag 這個型別），AccessTokenInterceptor 看到就用那個帳號的 token，不用「目前使用中的帳號」
    @POST("rooms/{public_id}/messages")
    suspend fun send(
        @Path("public_id") publicId: String,
        @Body body: SendMessageRequest,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Tag accountTag: AccountTag,
    ): ApiResult<MessageDto>
}
