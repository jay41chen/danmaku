package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import retrofit2.http.GET
import retrofit2.http.Query

interface RoomApi {
    // pageToken 為 null（第一頁）時 Retrofit 會省略這個 query 參數
    @GET("rooms")
    suspend fun listRooms(
        @Query("limit") limit: Int,
        @Query("page_token") pageToken: String?,
    ): RoomListResponse
}
