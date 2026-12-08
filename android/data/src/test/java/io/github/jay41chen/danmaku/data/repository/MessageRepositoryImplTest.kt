package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// MessageRepositoryImpl 的規格：
//   history：
//   | ApiResult                         | → RoomMessagesResult                         |
//   | Success(dtos)                     | Success(messages)，保留 server 順序（新的在前）|
//   | Failure(Other("room_not_found"))  | NotFound                                     |
//   | 其他 Failure（網路、Unavailable、Other(null)…）| Failure(error)                  |
//   send（content 原樣送出，不 trim）：
//   | ApiResult                                  | → SendMessageResult        |
//   | Success(dto)                               | Success(message)           |
//   | Failure(Other(code)) 且 code 以 "content_" 開頭 | InvalidContent(code)  |
//   | Failure(Other("room_not_found"))           | RoomNotFound               |
//   | Failure(RateLimited(s))                    | RateLimited(s)             |
//   | 其他（Other("invalid_json")、Other(null)、Unauthorized、NetworkError、Unavailable） | Failure(error) |
class MessageRepositoryImplTest {

    // 固定回傳指定結果，並記錄收到的 publicId 與 request body
    private class FakeMessageApi(
        private val historyResult: ApiResult<List<MessageDto>> = ApiResult.Success(emptyList()),
        private val sendResult: ApiResult<MessageDto> = ApiResult.Success(MessageDto(1, 1, "jay", "x")),
    ) : MessageApi {
        var lastPublicId: String? = null
        var lastBody: SendMessageRequest? = null

        override suspend fun history(publicId: String): ApiResult<List<MessageDto>> {
            lastPublicId = publicId
            return historyResult
        }

        override suspend fun send(publicId: String, body: SendMessageRequest): ApiResult<MessageDto> {
            lastPublicId = publicId
            lastBody = body
            return sendResult
        }
    }

    private fun repo(api: MessageApi) = MessageRepositoryImpl(api)

    private suspend fun sendWith(result: ApiResult<MessageDto>): SendMessageResult =
        repo(FakeMessageApi(sendResult = result)).send("p1", "hi")

    private suspend fun historyWith(result: ApiResult<List<MessageDto>>): RoomMessagesResult =
        repo(FakeMessageApi(historyResult = result)).history("p1")

    @Test
    fun history_success_keepsServerOrderAndMaps() = runTest {
        val result = historyWith(
            ApiResult.Success(listOf(MessageDto(2, 7, "jay", "b"), MessageDto(1, null, null, "a")))
        )

        assertEquals(
            RoomMessagesResult.Success(listOf(Message(2, 7, "jay", "b"), Message(1, null, null, "a"))),
            result,
        )
    }

    @Test
    fun history_roomNotFound_isNotFound() = runTest {
        assertEquals(
            RoomMessagesResult.NotFound,
            historyWith(ApiResult.Failure(ApiError.Other("room_not_found"))),
        )
    }

    @Test
    fun history_otherFailures_passThrough() = runTest {
        listOf(ApiError.NetworkError, ApiError.Unavailable, ApiError.Other(null), ApiError.Other("boom"))
            .forEach { error ->
                assertEquals(RoomMessagesResult.Failure(error), historyWith(ApiResult.Failure(error)))
            }
    }

    @Test
    fun history_usesPublicId() = runTest {
        val api = FakeMessageApi()
        repo(api).history("abc")

        assertEquals("abc", api.lastPublicId)
    }

    @Test
    fun send_success_mapsMessage() = runTest {
        assertEquals(
            SendMessageResult.Success(Message(9, 7, "jay", "hi")),
            sendWith(ApiResult.Success(MessageDto(9, 7, "jay", "hi"))),
        )
    }

    @Test
    fun send_contentCodes_areInvalidContent() = runTest {
        listOf("content_empty", "content_too_long", "content_invalid").forEach { code ->
            assertEquals(
                SendMessageResult.InvalidContent(code),
                sendWith(ApiResult.Failure(ApiError.Other(code))),
            )
        }
    }

    @Test
    fun send_roomNotFound() = runTest {
        assertEquals(
            SendMessageResult.RoomNotFound,
            sendWith(ApiResult.Failure(ApiError.Other("room_not_found"))),
        )
    }

    @Test
    fun send_rateLimited() = runTest {
        assertEquals(
            SendMessageResult.RateLimited(12),
            sendWith(ApiResult.Failure(ApiError.RateLimited(12))),
        )
    }

    @Test
    fun send_otherFailures_passThrough() = runTest {
        listOf(
            ApiError.Other("invalid_json"),
            ApiError.Other(null),
            ApiError.Unauthorized,
            ApiError.NetworkError,
            ApiError.Unavailable,
        ).forEach { error ->
            assertEquals(SendMessageResult.Failure(error), sendWith(ApiResult.Failure(error)))
        }
    }

    // content 不 trim、不改動；path 用傳入的 publicId
    @Test
    fun send_passesContentUnchangedAndUsesPublicId() = runTest {
        val api = FakeMessageApi()
        repo(api).send("abc", "  hi  ")

        assertEquals("  hi  ", api.lastBody?.content)
        assertEquals("abc", api.lastPublicId)
    }
}
