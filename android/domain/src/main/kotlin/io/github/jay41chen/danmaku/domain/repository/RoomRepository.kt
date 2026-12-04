package io.github.jay41chen.danmaku.domain.repository

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PopularRoom
import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.coroutines.flow.Flow

interface RoomRepository {
    fun rooms(): Flow<PagingData<Room>>

    // 熱門房間（依目前人數前 N 名），訂閱期間定期重抓；每次結果（成功或失敗）都 emit 一次
    fun popularRooms(): Flow<ApiResult<List<PopularRoom>>>
}
