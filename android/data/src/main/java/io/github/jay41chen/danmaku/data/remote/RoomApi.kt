package io.github.jay41chen.danmaku.data.remote

import io.github.jay41chen.danmaku.data.remote.dto.PopularRoomListResponse
import io.github.jay41chen.danmaku.data.remote.dto.RoomListResponse
import io.github.jay41chen.danmaku.domain.model.ApiResult
import retrofit2.http.GET
import retrofit2.http.Query

interface RoomApi {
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
}
