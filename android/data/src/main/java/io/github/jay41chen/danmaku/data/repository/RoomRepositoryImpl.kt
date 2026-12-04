package io.github.jay41chen.danmaku.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import io.github.jay41chen.danmaku.data.remote.RoomApi
import io.github.jay41chen.danmaku.data.remote.RoomPagingSource
import io.github.jay41chen.danmaku.domain.model.Room
import io.github.jay41chen.danmaku.domain.repository.RoomRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import javax.inject.Inject

private const val PAGE_SIZE = 20

internal class RoomRepositoryImpl @Inject constructor(
    private val remoteSource: RoomApi,
    private val errorJson: Json,
) : RoomRepository {

    override fun rooms(): Flow<PagingData<Room>> {
        val pagingConfig = PagingConfig(pageSize = PAGE_SIZE)
        val pager = Pager(
            config = pagingConfig,
        ) {
            RoomPagingSource(
                api = remoteSource,
                errorJson = errorJson,
            )
        }
        return pager.flow
    }
}
