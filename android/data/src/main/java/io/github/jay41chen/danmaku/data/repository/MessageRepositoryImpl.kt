package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.dto.toMessage
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import io.github.jay41chen.danmaku.domain.repository.MessageRepository
import javax.inject.Inject

internal class MessageRepositoryImpl @Inject constructor(
    private val remoteSource: MessageApi,
) : MessageRepository {

    // 歷史訊息：保留 server 的順序（新的在前）；404 room_not_found 轉成 NotFound，其他失敗原樣帶上去
    override suspend fun history(publicId: String): RoomMessagesResult {
        return when (val result = remoteSource.history(publicId)) {
            is ApiResult.Success -> RoomMessagesResult.Success(result.value.map { it.toMessage() })
            is ApiResult.Failure -> {
                val error = result.error
                if (error is ApiError.Other && error.code == "room_not_found") {
                    RoomMessagesResult.NotFound
                } else {
                    RoomMessagesResult.Failure(error)
                }
            }
        }
    }

    // 發送訊息：content 原樣送出（不 trim）；規則見 MessageRepositoryImplTest 開頭的表格
    override suspend fun send(publicId: String, content: String): SendMessageResult {
        return when (val result = remoteSource.send(publicId, SendMessageRequest(content))) {
            is ApiResult.Success -> SendMessageResult.Success(result.value.toMessage())
            is ApiResult.Failure -> result.error.toSendMessageResult()
        }
    }

    // 共用錯誤轉成 send 的結果；特有的是 content_* 開頭與 room_not_found 的 code，以及 RateLimited
    private fun ApiError.toSendMessageResult(): SendMessageResult.Error = when (this) {
        is ApiError.Other -> {
            val code = code
            if (code?.startsWith("content_") == true) {
                SendMessageResult.InvalidContent(code)
            } else if (code == "room_not_found") {
                SendMessageResult.RoomNotFound
            } else {
                SendMessageResult.Failure(this)
            }
        }

        is ApiError.RateLimited -> SendMessageResult.RateLimited(retryAfterSeconds)
        else -> SendMessageResult.Failure(this)
    }
}
