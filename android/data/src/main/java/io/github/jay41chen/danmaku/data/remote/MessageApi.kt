package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

interface MessageApi {
    // 房間最近的訊息（最多 100 則、新的在前），不需登入；房間不存在時 server 回 404 + room_not_found
    @GET("rooms/{public_id}/messages")
    suspend fun history(@Path("public_id") publicId: String): ApiResult<List<MessageDto>>

    // 發送訊息，需要登入；201 回傳該則訊息，400 帶 content_* 錯誤碼，404 為 room_not_found
    @POST("rooms/{public_id}/messages")
    suspend fun send(
        @Path("public_id") publicId: String,
        @Body body: SendMessageRequest,
    ): ApiResult<MessageDto>
}
