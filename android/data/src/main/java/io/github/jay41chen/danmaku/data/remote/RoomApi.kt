package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.CreateRoomRequest
import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomDetailDto
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

internal interface RoomApi {
    // pageToken 為 null（第一頁）時 Retrofit 會省略這個 query 參數
    @GET("rooms")
    suspend fun listRooms(
        @Query("limit") limit: Int,
        @Query("page_token") pageToken: String?,
    ): ApiResult<RoomListResponse>

    // 熱門房間：不分頁，sort=viewers 時 server 回人數前 limit 名
    @GET("rooms")
    suspend fun listPopularRooms(
        @Query("sort") sort: String,
        @Query("limit") limit: Int,
    ): ApiResult<PopularRoomListResponse>

    // 單一房間的詳細資料；房間不存在時 server 回 404 + room_not_found
    @GET("rooms/{public_id}")
    suspend fun getRoom(@Path("public_id") publicId: String): ApiResult<RoomDetailDto>

    // 建立房間；201 回傳的 body 和 getRoom 同一個形狀，400 帶 room_name_* 錯誤碼，403 為 room_limit_reached
    @POST("rooms")
    suspend fun createRoom(@Body body: CreateRoomRequest): ApiResult<RoomDetailDto>
}
