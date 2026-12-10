package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.ServerApi
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.repository.ServerRepository
import javax.inject.Inject

internal class ServerRepositoryImpl @Inject constructor(
    private val api: ServerApi,
) : ServerRepository {
    // 只看有沒有 2xx：5xx（主機 proxy 在開機中回的）、網路錯誤都是 Failure
    override suspend fun ping(): Boolean = api.ping() is ApiResult.Success
}
