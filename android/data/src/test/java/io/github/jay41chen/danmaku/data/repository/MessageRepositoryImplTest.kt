package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositoryImplTest {

    // 固定回傳指定結果，並記錄收到的 publicId 與 request body；
    // historyGate 不為 null 時，history() 會先等它完成（模擬很慢的 GET）
    private class FakeMessageApi(
        private val historyResult: ApiResult<List<MessageDto>> = ApiResult.Success(emptyList()),
        private val sendResult: ApiResult<MessageDto> = ApiResult.Success(MessageDto(1, 1, "jay", "x")),
        private val historyGate: CompletableDeferred<Unit>? = null,
    ) : MessageApi {
        var lastPublicId: String? = null
        var lastBody: SendMessageRequest? = null

        override suspend fun history(publicId: String): ApiResult<List<MessageDto>> {
            historyGate?.await()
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

    // --- roomMessages：同一個 repo instance 同時給 send 與 roomMessages 用 ---

    private fun dto(id: Long) = MessageDto(id, 1, "u", "m$id")

    private fun msg(id: Long) = Message(id, 1, "u", "m$id")

    private fun success(vararg ids: Long) = RoomMessagesResult.Success(ids.map { msg(it) })

    @Test
    fun roomMessages_historySuccess_emitsSortedSuccess() = runTest {
        // server 回新的在前
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(2), dto(1)))))
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        assertEquals(success(1, 2), results.last())
    }

    @Test
    fun roomMessages_historyNotFound_emitsNotFound() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.Other("room_not_found"))))
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        assertEquals(listOf<RoomMessagesResult>(RoomMessagesResult.NotFound), results)
    }

    @Test
    fun roomMessages_historyFailure_emitsFailure() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.NetworkError)))
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        assertEquals(listOf<RoomMessagesResult>(RoomMessagesResult.Failure(ApiError.NetworkError)), results)
    }

    @Test
    fun roomMessages_sendWhileCollecting_listIncludesSent() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        launch { repo.send("p1", "x") }
        runCurrent()

        assertEquals(success(1, 5), results.last())
    }

    @Test
    fun roomMessages_sendToOtherRoom_notIncluded() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()
        val countBefore = results.size

        launch { repo.send("p2", "x") }
        runCurrent()

        assertEquals(success(1), results.last())
        assertEquals(countBefore, results.size)
    }

    @Test
    fun roomMessages_sendFailure_noExtraEmission() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Failure(ApiError.NetworkError),
            )
        )
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()
        val countBefore = results.size

        launch { repo.send("p1", "x") }
        runCurrent()

        assertEquals(countBefore, results.size)
    }

    @Test
    fun roomMessages_historyAndSentSameId_deduped() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(5))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        launch { repo.send("p1", "x") }
        runCurrent()

        assertEquals(success(5), results.last())
    }

    // 守住「先訂閱再抓歷史」（onSubscription）：歷史還在抓的時候送出的訊息不能掉。
    // 若把 onSubscription 換成 onStart，這個測試必須變紅
    @Test
    fun roomMessages_sendDuringSlowHistory_notLost() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
                historyGate = gate,
            )
        )
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1").toList(results) }
        runCurrent()

        // send 會卡在 emit，直到 collector 接收；這是預期的
        launch { repo.send("p1", "x") }
        runCurrent()

        gate.complete(Unit)
        runCurrent()

        assertTrue(results.isNotEmpty())
        assertEquals(success(1, 5), results.last())
    }

    // 沒有人在 collect roomMessages 時，send 不能卡住
    @Test
    fun send_withoutCollector_returnsSuccess() = runTest {
        val repo = repo(FakeMessageApi(sendResult = ApiResult.Success(dto(5))))

        assertEquals(SendMessageResult.Success(msg(5)), repo.send("p1", "x"))
    }
}
