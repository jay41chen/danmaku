package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.remote.realtime.ServerFrame
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.RoomMessagesResult
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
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

    private companion object {
        const val RESYNC_DELAY_MS = 3_000L
    }

    // 固定回傳指定結果，並記錄收到的 publicId 與 request body；
    // historyGate 不為 null 時，history() 會先等它完成（模擬很慢的 GET）
    private class FakeMessageApi(
        private val historyResult: ApiResult<List<MessageDto>> = ApiResult.Success(emptyList()),
        private val sendResult: ApiResult<MessageDto> = ApiResult.Success(MessageDto(1, 1, "jay", "x")),
        private val historyGate: CompletableDeferred<Unit>? = null,
    ) : MessageApi {
        var lastPublicId: String? = null
        var lastBody: SendMessageRequest? = null

        // history() 被呼叫的次數；historyResult 可以在兩次呼叫之間改
        var historyCalls = 0
            private set
        var currentHistoryResult: ApiResult<List<MessageDto>> = historyResult

        // 只對下一次 history() 生效的 gate（第一次呼叫不被擋，由 historyGate 控制）；用來模擬 JoinOk 重抓時很慢的 GET
        var nextHistoryGate: CompletableDeferred<Unit>? = null

        override suspend fun history(publicId: String): ApiResult<List<MessageDto>> {
            historyCalls++
            historyGate?.await()
            val gate = nextHistoryGate
            nextHistoryGate = null
            gate?.await()
            lastPublicId = publicId
            return currentHistoryResult
        }

        override suspend fun send(publicId: String, body: SendMessageRequest): ApiResult<MessageDto> {
            lastPublicId = publicId
            lastBody = body
            return sendResult
        }
    }

    // 每次 roomEvents 都建一條新的 MutableSharedFlow（測試用 emit 送 frame），並記錄訂閱的 publicId；預設什麼都不 emit
    private class FakeRoomEventSource : RoomEventSource {
        val subscribedIds = mutableListOf<String>()
        val flows = mutableListOf<MutableSharedFlow<ServerFrame>>()

        override fun roomEvents(publicId: String): Flow<ServerFrame> {
            subscribedIds += publicId
            val flow = MutableSharedFlow<ServerFrame>()
            flows += flow
            return flow
        }

        // emit 會 suspend 到所有 collector 收下為止（沒有 buffer）；collector 卡住時（例如在等很慢的歷史）要用 launch 包起來
        suspend fun emit(frame: ServerFrame) {
            flows.last().emit(frame)
        }
    }

    // resync 重抓延遲固定 3 秒（虛擬時間），測試才能精準檢查 2_999 ms / 3_000 ms
    private val testConfig = RealtimeConfig(
        backoff = { 1_000L },
        backgroundGraceMillis = 5_000L,
        resyncDelayMillis = { RESYNC_DELAY_MS },
        joinTimeoutMillis = 5_000L,
    )

    private fun repo(api: MessageApi, source: RoomEventSource = FakeRoomEventSource()) =
        MessageRepositoryImpl(api, source, testConfig)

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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
        runCurrent()

        assertEquals(success(1, 2), results.last())
    }

    @Test
    fun roomMessages_historyNotFound_emitsNotFound() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.Other("room_not_found"))))
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
        runCurrent()

        assertEquals(listOf<RoomMessagesResult>(RoomMessagesResult.NotFound), results)
    }

    @Test
    fun roomMessages_historyFailure_emitsFailure() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.NetworkError)))
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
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

    // --- roomMessages 加上 WebSocket 事件 ---

    private fun msgBy(id: Long, userId: Long?) = Message(id, userId, "u", "m$id")

    private fun dtoBy(id: Long, userId: Long?) = MessageDto(id, userId, "u", "m$id")

    // 測試要的東西：repo、fake source、api、收到的結果
    private class WsSetup(
        val repo: MessageRepositoryImpl,
        val source: FakeRoomEventSource,
        val api: FakeMessageApi,
        val results: MutableList<RoomMessagesResult>,
    )

    private fun kotlinx.coroutines.test.TestScope.startWs(
        api: FakeMessageApi,
        selfId: Long? = null,
        publicId: String = "p1",
    ): WsSetup {
        val source = FakeRoomEventSource()
        val repo = repo(api, source)
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages(publicId, selfId).toList(results) }
        runCurrent()
        return WsSetup(repo, source, api, results)
    }

    @Test
    fun roomMessages_subscribesRoomEventsWithPublicId() = runTest {
        val ws = startWs(FakeMessageApi(), publicId = "abc")

        assertEquals(listOf("abc"), ws.source.subscribedIds)
    }

    @Test
    fun roomMessages_newMessageAfterHistory_appears() = runTest {
        val ws = startWs(FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1)))))

        ws.source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()

        assertEquals(success(1, 2), ws.results.last())
    }

    @Test
    fun roomMessages_newMessageSameIdAsSent_oneCopy() = runTest {
        val ws = startWs(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )

        launch { ws.repo.send("p1", "x") }
        runCurrent()
        ws.source.emit(ServerFrame.NewMessage(msg(5)))
        runCurrent()

        assertEquals(success(1, 5), ws.results.last())
    }

    @Test
    fun roomMessages_userHiddenOther_removesTheirMessages() = runTest {
        val ws = startWs(
            FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(1, 7), dtoBy(2, 42)))),
            selfId = 7,
        )

        ws.source.emit(ServerFrame.UserHidden(42))
        runCurrent()

        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7))), ws.results.last())
    }

    // shadow-ban：關於自己的 user_hidden 要忽略（server 沒擋到以訪客身分重連的那條連線）
    @Test
    fun roomMessages_userHiddenSelf_ignored() = runTest {
        val ws = startWs(
            FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(1, 7), dtoBy(2, 42)))),
            selfId = 7,
        )
        val countBefore = ws.results.size

        ws.source.emit(ServerFrame.UserHidden(7))
        runCurrent()

        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7), msgBy(2, 42))), ws.results.last())
        assertEquals(countBefore, ws.results.size)
    }

    @Test
    fun roomMessages_selfIdNull_userHiddenApplied() = runTest {
        val ws = startWs(
            FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(1, 7), dtoBy(2, 42)))),
            selfId = null,
        )

        ws.source.emit(ServerFrame.UserHidden(7))
        runCurrent()

        assertEquals(RoomMessagesResult.Success(listOf(msgBy(2, 42))), ws.results.last())
    }

    @Test
    fun roomMessages_joinOk_refetchesHistoryAndMerges() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)
        assertEquals(1, api.historyCalls)

        api.currentHistoryResult = ApiResult.Success(listOf(dto(3), dto(2)))
        ws.source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()

        assertEquals(2, api.historyCalls)
        assertEquals(success(1, 2, 3), ws.results.last())
    }

    // JoinOk 重抓歷史很慢（GET 還沒回來）時，後面的 frame 不會被擋住：新訊息馬上出現、user_hidden 馬上生效；
    // GET 回來（帶著 42 的訊息）之後，最終的 list 仍然不含 42、且含新訊息（reducer 不依賴順序）
    @Test
    fun roomMessages_joinOkSlowHistory_laterFramesNotBlockedAndFinalListCorrect() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(1, 7))))
        val ws = startWs(api)

        val gate = CompletableDeferred<Unit>()
        api.nextHistoryGate = gate
        api.currentHistoryResult = ApiResult.Success(listOf(dtoBy(2, 42), dtoBy(1, 7)))
        ws.source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()

        ws.source.emit(ServerFrame.NewMessage(msgBy(3, 8)))
        runCurrent()
        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7), msgBy(3, 8))), ws.results.last())

        ws.source.emit(ServerFrame.UserHidden(42))
        runCurrent()
        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7), msgBy(3, 8))), ws.results.last())

        gate.complete(Unit)
        runCurrent()

        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7), msgBy(3, 8))), ws.results.last())
    }

    // 第一次歷史很慢時收到 user_hidden：歷史回來（帶著 42 的訊息）之後最終 list 不含 42 的訊息
    @Test
    fun roomMessages_firstHistorySlow_userHiddenBeforeReturn_excludedInFinalList() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeRoomEventSource()
        val api = FakeMessageApi(
            historyResult = ApiResult.Success(listOf(dtoBy(1, 7), dtoBy(2, 42))),
            historyGate = gate,
        )
        val repo = repo(api, source)
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
        runCurrent()

        source.emit(ServerFrame.UserHidden(42))
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(RoomMessagesResult.Success(listOf(msgBy(1, 7))), results.last())
    }

    // 第一次歷史很慢時收到新訊息：歷史回來之後，那則訊息在 list 裡
    @Test
    fun roomMessages_firstHistorySlow_newMessageBeforeReturn_inListAfterHistory() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeRoomEventSource()
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))), historyGate = gate)
        val repo = repo(api, source)
        val results = mutableListOf<RoomMessagesResult>()
        backgroundScope.launch { repo.roomMessages("p1", null).toList(results) }
        runCurrent()

        source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(success(1, 2), results.last())
    }

    // resync 要延遲 3 秒才重抓：2_999 ms 還沒抓、3_000 ms 抓，結果併進 list
    @Test
    fun roomMessages_resync_refetchesAfterDelayAndMerges() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)
        assertEquals(1, api.historyCalls)

        api.currentHistoryResult = ApiResult.Success(listOf(dto(2), dto(1)))
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS - 1)
        runCurrent()
        assertEquals(1, api.historyCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.historyCalls)
        assertEquals(success(1, 2), ws.results.last())
    }

    // 延遲期間內的多個 resync 合併成一次重抓
    @Test
    fun roomMessages_twoResyncsWithinDelay_oneExtraFetch() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)

        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(800)
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS * 2)
        runCurrent()

        assertEquals(2, api.historyCalls)
    }

    // resync 的 GET 還在途中時又收到 resync：要再排一次，一個延遲後再抓（共 3 次）
    @Test
    fun roomMessages_resyncWhileResyncGetInFlight_schedulesAnotherFetch() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)

        val gate = CompletableDeferred<Unit>()
        api.nextHistoryGate = gate
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS)
        runCurrent()
        assertEquals(2, api.historyCalls)

        // 第二次 GET 還卡在 gate
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS - 1)
        runCurrent()
        assertEquals(2, api.historyCalls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, api.historyCalls)

        gate.complete(Unit)
        runCurrent()
        assertEquals(3, api.historyCalls)
    }

    // resync 排程中收到新訊息：訊息馬上出現，不受 resync 延遲影響
    @Test
    fun roomMessages_newMessageRightAfterResync_appearsImmediately() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)

        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        ws.source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()

        assertEquals(success(1, 2), ws.results.last())
        assertEquals(1, api.historyCalls)
    }

    // collect 被取消時，已排程還沒開始的 resync 重抓不能再執行
    @Test
    fun roomMessages_collectorCancelledWhileResyncScheduled_noFetch() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val source = FakeRoomEventSource()
        val repo = repo(api, source)
        val job = launch { repo.roomMessages("p1", null).toList(mutableListOf()) }
        runCurrent()

        source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        job.cancel()
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS * 2)
        runCurrent()

        assertEquals(1, api.historyCalls)
    }
}
