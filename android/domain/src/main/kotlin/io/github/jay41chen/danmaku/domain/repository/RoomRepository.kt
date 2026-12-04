package io.github.jay41chen.danmaku.domain.repository

import androidx.paging.PagingData
import io.github.jay41chen.danmaku.domain.model.Room
import kotlinx.coroutines.flow.Flow

interface RoomRepository {
    fun rooms(): Flow<PagingData<Room>>
}
