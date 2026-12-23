package io.github.jay41chen.danmaku.data.repository

import retrofit2.Response
import okhttp3.Headers.Companion.headersOf
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Job
import io.github.jay41chen.danmaku.domain.model.map
import io.github.jay41chen.danmaku.domain.model.RoomMessagesCommand
import io.github.jay41chen.danmaku.domain.model.OlderLoadStatus
import io.github.jay41chen.danmaku.data.di.IdempotencyKeyGenerator
import io.github.jay41chen.danmaku.data.local.InMemoryPendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.data.remote.dto.SendMessageRequest
import io.github.jay41chen.danmaku.data.remote.interceptor.AccountTag
import io.github.jay41chen.danmaku.data.remote.realtime.RealtimeConfig
import io.github.jay41chen.danmaku.data.remote.realtime.RoomEventSource
import io.github.jay41chen.danmaku.data.remote.realtime.ServerFrame
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.DanmakuEffect
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.RoomMessagesState
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// MessageRepositoryImpl 的規格：
//   history：
//   | ApiResult                         | → RoomMessagesState                         |
//   | Success(dtos)                     | Loaded(messages)，保留 server 順序（新的在前）|
//   | Failure(Other("room_not_found"))  | NotFound                                     |
//   | 其他 Failure（網路、Unavailable、Other(null)…）| Failed(error)                    |
//   send（outbox）：send 只建立一筆 Sending 的待送紀錄並在 app scope 送出，deliver 依結果更新：
//   | ApiResult                                  | → 待送紀錄 / 事件                                  |
//   | Success(dto)                               | 先 emit Sent(message)，再移除紀錄                    |
//   | Failure(Other(code)) 且 code 以 "content_" 開頭 | 紀錄變 Failed(InvalidContent(code))             |
//   | Failure(Other("room_not_found"))           | Failed(RoomNotFound)                               |
//   | Failure(RateLimited(s))                    | Failed(RateLimited(s))                             |
//   | 其他（Other("invalid_json")、Other(null)、Unauthorized、NetworkError、Unavailable） | Failed(Other(error)) |
//   resend：只有存在且 Failed 的紀錄才會重送（同一個 key）；其他情況不發 request
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositoryImplTest {

    private companion object {
        const val RESYNC_DELAY_MS = 3_000L
        const val RATE_LIMIT_JITTER_MS = 300L
    }

    // 固定回傳指定結果，並記錄收到的 publicId 與 request body；
    // historyGate 不為 null 時，history() 會先等它完成（模擬很慢的 GET）
    private class FakeMessageApi(
        private val historyResult: ApiResult<List<MessageDto>> = ApiResult.Success(emptyList()),
        private val sendResult: ApiResult<MessageDto> = ApiResult.Success(MessageDto(1, 1, "jay", "x")),
        private val historyGate: CompletableDeferred<Unit>? = null,
        // 不為 null 時，send() 會先等它完成（模擬還在飛的 POST）
        private val sendGate: CompletableDeferred<Unit>? = null,
    ) : MessageApi {
        var lastPublicId: String? = null
        var lastBody: SendMessageRequest? = null

        // 每次 send() 收到的 Idempotency-Key（依呼叫順序）與 (publicId, content)
        val sendKeys = mutableListOf<String>()

        // 每次 send() 收到的 AccountTag 的 userId（依呼叫順序）
        val sendOwners = mutableListOf<Long>()
        val sendRequests = mutableListOf<Pair<String, String>>()

        // 可以在兩次 send() 之間改；send() 回傳它
        var currentSendResult: ApiResult<MessageDto> = sendResult

        // history() 被呼叫的次數；historyResult 可以在兩次呼叫之間改
        var historyCalls = 0
            private set
        var currentHistoryResult: ApiResult<List<MessageDto>> = historyResult

        // 只對下一次 history() 生效的 gate（第一次呼叫不被擋，由 historyGate 控制）；用來模擬 JoinOk 重抓時很慢的 GET
        var nextHistoryGate: CompletableDeferred<Unit>? = null

        // 第 N 次（從 1 起算）history() 專用的行為：有設就整個取代那次的 gate 與結果（lambda 可以 suspend，回傳那次的結果）
        val historyCallOverrides = mutableMapOf<Int, suspend () -> ApiResult<List<MessageDto>>>()

        // 每次 history() 收到的 beforeId（依呼叫順序）；null = 抓最新一頁
        val beforeIds = mutableListOf<Long?>()

        // 回應的 Has-More header；null = 不帶（舊版 server）
        var hasMoreHeader: String? = null

        override suspend fun history(publicId: String, beforeId: Long?): ApiResult<Response<List<MessageDto>>> {
            beforeIds += beforeId
            return historyResultOfThisCall(publicId).map { page ->
                val headers = hasMoreHeader?.let { headersOf("Has-More", it) } ?: headersOf()
                Response.success(page, headers)
            }
        }

        private suspend fun historyResultOfThisCall(publicId: String): ApiResult<List<MessageDto>> {
            historyCalls++
            historyCallOverrides[historyCalls]?.let { return it() }
            historyGate?.await()
            val gate = nextHistoryGate
            nextHistoryGate = null
            gate?.await()
            lastPublicId = publicId
            return currentHistoryResult
        }

        override suspend fun send(
            publicId: String,
            body: SendMessageRequest,
            idempotencyKey: String,
            accountTag: AccountTag,
        ): ApiResult<MessageDto> {
            sendOwners += accountTag.userId
            lastPublicId = publicId
            lastBody = body
            sendKeys += idempotencyKey
            sendRequests += publicId to body.content
            sendGate?.await()
            return currentSendResult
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
        roomSwitchGraceMillis = 0L,
        resyncDelayMillis = { RESYNC_DELAY_MS },
        rateLimitJitterMillis = { RATE_LIMIT_JITTER_MS },
        joinTimeoutMillis = 5_000L,
    )

    // 依序給固定的 key；用完還要就丟錯，免得測試悄悄拿到沒預期的 key
    private class FixedKeys(vararg keys: String) : IdempotencyKeyGenerator {
        private val queue = ArrayDeque(keys.toList())
        override fun newKey(): String = queue.removeFirst()
    }

    // app scope 用 backgroundScope：和真的 @ApplicationScope 一樣，不屬於呼叫 send 的那個 coroutine
    private fun TestScope.repo(
        api: MessageApi,
        source: RoomEventSource = FakeRoomEventSource(),
        store: PendingSendLocalDataSource = InMemoryPendingSendLocalDataSource(),
        keys: IdempotencyKeyGenerator = FixedKeys("k1", "k2", "k3"),
        scope: CoroutineScope = backgroundScope,
        config: RealtimeConfig = testConfig,
    ) = MessageRepositoryImpl(api, source, config, store, keys, scope)

    private suspend fun TestScope.historyWith(result: ApiResult<List<MessageDto>>): RoomMessagesState =
        repo(FakeMessageApi(historyResult = result)).history("p1")

    // 送一則（key 固定 k1），跑完送出，回傳之後那筆紀錄的狀態；成功時紀錄已被移除 → null
    private suspend fun TestScope.sendAndSettle(result: ApiResult<MessageDto>): PendingSend? {
        val store = InMemoryPendingSendLocalDataSource()
        val repo = repo(FakeMessageApi(sendResult = result), store = store)
        repo.send("p1", "hi", 7)
        runCurrent()
        return store.get("k1")
    }

    @Test
    fun history_success_keepsServerOrderAndMaps() = runTest {
        val result = historyWith(
            ApiResult.Success(listOf(MessageDto(2, 7, "jay", "b"), MessageDto(1, null, null, "a")))
        )

        assertEquals(
            listOf(Message(2, 7, "jay", "b"), Message(1, null, null, "a")),
            messagesOf(result),
        )
    }

    @Test
    fun history_roomNotFound_isNotFound() = runTest {
        assertEquals(
            RoomMessagesState.NotFound,
            historyWith(ApiResult.Failure(ApiError.Other("room_not_found"))),
        )
    }

    @Test
    fun history_otherFailures_passThrough() = runTest {
        listOf(ApiError.NetworkError, ApiError.Unavailable, ApiError.Other(null), ApiError.Other("boom"))
            .forEach { error ->
                assertEquals(RoomMessagesState.Failed(error), historyWith(ApiResult.Failure(error)))
            }
    }

    @Test
    fun history_usesPublicId() = runTest {
        val api = FakeMessageApi()
        repo(api).history("abc")

        assertEquals("abc", api.lastPublicId)
    }

    // ---- send / resend / deliver（outbox）----

    private fun failed(error: SendError) = PendingSendStatus.Failed(error)

    // send 馬上建立 Sending 紀錄（用產生的 key），並帶著 Idempotency-Key 送出；content 不 trim
    @Test
    fun send_addsSendingRecordAndPostsWithKey() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendGate = gate)
        val repo = repo(api, store = store)

        repo.send("abc", "  hi  ", 7)
        runCurrent()

        assertEquals(
            listOf(PendingSend("k1", "abc", "  hi  ", 7, PendingSendStatus.Sending)),
            repo.pendingSends("abc", 7).first(),
        )
        assertEquals(listOf("k1"), api.sendKeys)
        assertEquals(listOf("abc" to "  hi  "), api.sendRequests)
    }

    // 每次 send 用新的 key
    @Test
    fun send_twice_usesDifferentKeys() = runTest {
        val api = FakeMessageApi()
        val repo = repo(api)

        repo.send("p1", "a", 7)
        repo.send("p1", "b", 7)
        runCurrent()

        assertEquals(listOf("k1", "k2"), api.sendKeys)
    }

    // pendingSends 只給這間房的
    @Test
    fun pendingSends_onlyThatRoom() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(FakeMessageApi(sendGate = gate))

        repo.send("p1", "a", 7)
        repo.send("p2", "b", 7)
        runCurrent()

        assertEquals(listOf("k1"), repo.pendingSends("p1", 7).first().map { it.key })
        assertEquals(listOf("k2"), repo.pendingSends("p2", 7).first().map { it.key })
    }

    // pendingSends 只給這個帳號的；null（訪客）= 空
    @Test
    fun pendingSends_filtersByOwner_nullIsEmpty() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(FakeMessageApi(sendGate = gate))

        repo.send("p1", "a", 7)
        repo.send("p1", "b", 8)
        runCurrent()

        assertEquals(listOf("k1"), repo.pendingSends("p1", 7).first().map { it.key })
        assertEquals(listOf("k2"), repo.pendingSends("p1", 8).first().map { it.key })
        assertEquals(emptyList<PendingSend>(), repo.pendingSends("p1", 99).first())
        assertEquals(emptyList<PendingSend>(), repo.pendingSends("p1", null).first())
    }

    // deliver 帶 AccountTag(owner)：用按送出的帳號的 token，不是目前使用中的帳號
    @Test
    fun send_attachesAccountTagOfOwner() = runTest {
        val api = FakeMessageApi()
        val repo = repo(api)

        repo.send("p1", "hi", 42)
        runCurrent()

        assertEquals(listOf(42L), api.sendOwners)
    }

    // 重送也用原本的帳號（「切換帳號」後 resend 仍是 owner）
    @Test
    fun resend_afterSwitchingAccount_stillUsesOwnerTag() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val repo = repo(api, store = store)
        repo.send("p1", "hi", 42)
        runCurrent()
        // 帳號 99 此刻是目前使用者，看不到這筆；但 key 直接 resend 時仍用 owner 的 tag
        assertEquals(emptyList<PendingSend>(), repo.pendingSends("p1", 99).first())

        repo.resend("k1")
        runCurrent()

        assertEquals(listOf(42L, 42L), api.sendOwners)
    }

    @Test
    fun deliver_success_removesRecord() = runTest {
        assertEquals(null, sendAndSettle(ApiResult.Success(MessageDto(9, 7, "jay", "hi"))))
    }

    // 成功：Sent 事件要在紀錄移除「之前」就已經送到 roomMessages 的 collector（短暫兩個都顯示，好過短暫兩個都沒有）
    @Test
    fun deliver_success_emitsSentBeforeRemovingRecord() = runTest {
        val gate = CompletableDeferred<Unit>()
        val inner = InMemoryPendingSendLocalDataSource()
        val results = mutableListOf<RoomMessagesState>()
        // 移除當下 collector 已經收到的 list 長度
        var resultsWhenRemoved: Int? = null
        val store = object : PendingSendLocalDataSource by inner {
            override suspend fun remove(key: String) {
                resultsWhenRemoved = results.size
                inner.remove(key)
            }
        }
        val repo = repo(
            FakeMessageApi(sendResult = ApiResult.Success(dto(5)), sendGate = gate),
            store = store,
        )
        // Unconfined：emit 一發出 collector 就在同一個呼叫裡收下，才能比較先後
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()
        val before = results.size

        repo.send("p1", "x", 7)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(before + 1, resultsWhenRemoved)
        assertEquals(success(5).messages, messagesOf(results.last()))
    }

    @Test
    fun deliver_contentCodes_markFailedInvalidContent() = runTest {
        listOf("content_empty", "content_too_long", "content_invalid").forEach { code ->
            val store = InMemoryPendingSendLocalDataSource()
            val repo = repo(
                FakeMessageApi(sendResult = ApiResult.Failure(ApiError.Other(code))),
                store = store,
                keys = FixedKeys("k1"),
            )
            repo.send("p1", "hi", 7)
            runCurrent()
            assertEquals(failed(SendError.InvalidContent(code)), store.get("k1")?.status)
        }
    }

    @Test
    fun deliver_roomNotFound_marksFailed() = runTest {
        assertEquals(
            PendingSend("k1", "p1", "hi", 7, failed(SendError.RoomNotFound)),
            sendAndSettle(ApiResult.Failure(ApiError.Other("room_not_found"))),
        )
    }

    @Test
    fun deliver_rateLimited_marksFailedWithSeconds() = runTest {
        assertEquals(
            PendingSend("k1", "p1", "hi", 7, failed(SendError.RateLimited(12))),
            sendAndSettle(ApiResult.Failure(ApiError.RateLimited(12))),
        )
    }

    @Test
    fun deliver_otherFailures_markFailedWithError() = runTest {
        listOf(
            ApiError.Other("invalid_json"),
            ApiError.Other(null),
            ApiError.Unauthorized,
            ApiError.NetworkError,
            ApiError.Unavailable,
        ).forEach { error ->
            assertEquals(
                failed(SendError.Other(error)),
                sendAndSettle(ApiResult.Failure(error))?.status,
            )
        }
    }

    // 失敗時不發 Sent：roomMessages 不會多出東西
    @Test
    fun deliver_failure_emitsNoSent() = runTest {
        val repo = repo(FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError)))
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()
        val countBefore = results.size

        repo.send("p1", "x", 7)
        runCurrent()

        assertEquals(countBefore, results.size)
    }

    // resend：Failed 的紀錄用同一個 key 再送，並且先變 Sending
    @Test
    fun resend_failedRecord_reusesKeyAndGoesSending() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val repo = repo(api, store = store)
        repo.send("p1", "hi", 7)
        runCurrent()
        assertEquals(failed(SendError.Other(ApiError.NetworkError)), store.get("k1")?.status)
        val gate = CompletableDeferred<Unit>()
        val api2 = FakeMessageApi(sendGate = gate)
        val resendRepo = repo(api2, store = store)

        resendRepo.resend("k1")
        runCurrent()

        assertEquals(PendingSendStatus.Sending, store.get("k1")?.status)
        assertEquals(listOf("k1"), api2.sendKeys)
        assertEquals(listOf("p1" to "hi"), api2.sendRequests)

        gate.complete(Unit)
        runCurrent()
        assertEquals(null, store.get("k1"))
    }

    // resend 又失敗：回到 Failed（新的錯誤）
    @Test
    fun resend_failsAgain_backToFailed() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val repo = repo(api, store = store)
        repo.send("p1", "hi", 7)
        runCurrent()
        api.currentSendResult = ApiResult.Failure(ApiError.RateLimited(5))

        repo.resend("k1")
        runCurrent()

        assertEquals(failed(SendError.RateLimited(5)), store.get("k1")?.status)
        assertEquals(listOf("k1", "k1"), api.sendKeys)
    }

    // 不存在的 key、或不是 Failed（還在 Sending）：什麼都不做、不發 request
    @Test
    fun resend_unknownOrSendingKey_doesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeMessageApi(sendGate = gate)
        val repo = repo(api)
        repo.send("p1", "hi", 7)
        runCurrent()
        assertEquals(listOf("k1"), api.sendKeys)

        repo.resend("nope")
        repo.resend("k1")
        runCurrent()

        assertEquals(listOf("k1"), api.sendKeys)
        assertEquals(listOf(PendingSendStatus.Sending), repo.pendingSends("p1", 7).first().map { it.status })
    }

    // 連續兩次 resend 同一筆 Failed 紀錄：只有第一次拿到「Failed → Sending」，只發一個 POST
    @Test
    fun resend_twiceBackToBack_postsOnce() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val repo = repo(api, store = store)
        repo.send("p1", "hi", 7)
        runCurrent()
        assertEquals(listOf("k1"), api.sendKeys)

        repo.resend("k1")
        repo.resend("k1")
        runCurrent()

        assertEquals(listOf("k1", "k1"), api.sendKeys)
    }

    // 呼叫端的 coroutine 被取消（例如離開房間）：POST 照樣跑完、紀錄照樣被移除
    @Test
    fun send_callerCancelled_deliveryStillCompletes() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Success(dto(5)), sendGate = gate)
        val repo = repo(api, store = store)
        val caller = launch { repo.send("p1", "hi", 7) }
        runCurrent()
        assertEquals(listOf("k1"), api.sendKeys)

        caller.cancel()
        gate.complete(Unit)
        runCurrent()

        assertEquals(null, store.get("k1"))
    }

    @Test
    fun discard_removesRecord() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(FakeMessageApi(sendGate = gate))
        repo.send("p1", "hi", 7)
        runCurrent()

        repo.discard("k1")

        assertEquals(emptyList<PendingSend>(), repo.pendingSends("p1", 7).first())
    }

    @Test
    fun discard_unknownKey_doesNothing() = runTest {
        val repo = repo(FakeMessageApi(sendGate = CompletableDeferred()))
        repo.send("p1", "hi", 7)
        runCurrent()

        repo.discard("nope")

        assertEquals(listOf("k1"), repo.pendingSends("p1", 7).first().map { it.key })
    }

    // --- roomMessages：同一個 repo instance 同時給 send 與 roomMessages 用 ---

    private fun dto(id: Long) = MessageDto(id, 1, "u", "m$id")

    private fun msg(id: Long) = Message(id, 1, "u", "m$id")

    private fun success(vararg ids: Long) = RoomMessagesState.Loaded(ids.map { msg(it) })

    private fun messagesOf(result: RoomMessagesState): List<Message> =
        (result as RoomMessagesState.Loaded).messages

    @Test
    fun roomMessages_historySuccess_emitsSortedLoaded() = runTest {
        // server 回新的在前
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(2), dto(1)))))
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        assertEquals(success(1, 2).messages, messagesOf(results.last()))
    }

    @Test
    fun roomMessages_historyNotFound_emitsNotFound() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.Other("room_not_found"))))
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.NotFound), results)
    }

    // 用不會重試的錯誤（Other）：NetworkError / Unavailable 會重試，那些情境在後面的 retry 測試
    @Test
    fun roomMessages_historyFailure_emitsFailed() = runTest {
        val repo = repo(FakeMessageApi(historyResult = ApiResult.Failure(ApiError.Other("boom"))))
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.Failed(ApiError.Other("boom"))), results)
    }

    @Test
    fun roomMessages_sendWhileCollecting_listIncludesSent() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        launch { repo.send("p1", "x", 7) }
        runCurrent()

        assertEquals(success(1, 5).messages, messagesOf(results.last()))
    }

    @Test
    fun roomMessages_sendToOtherRoom_notIncluded() = runTest {
        val repo = repo(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()
        val countBefore = results.size

        launch { repo.send("p2", "x", 7) }
        runCurrent()

        assertEquals(success(1).messages, messagesOf(results.last()))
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
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()
        val countBefore = results.size

        launch { repo.send("p1", "x", 7) }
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
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        launch { repo.send("p1", "x", 7) }
        runCurrent()

        assertEquals(success(5).messages, messagesOf(results.last()))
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
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        // send 會卡在 emit，直到 collector 接收；這是預期的
        launch { repo.send("p1", "x", 7) }
        runCurrent()

        gate.complete(Unit)
        runCurrent()

        assertTrue(results.isNotEmpty())
        assertEquals(success(1, 5).messages, messagesOf(results.last()))
    }

    // 沒有人在 collect roomMessages 時，送出不能卡住：紀錄照樣被移除
    @Test
    fun send_withoutCollector_stillCompletes() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val repo = repo(FakeMessageApi(sendResult = ApiResult.Success(dto(5))), store = store)

        repo.send("p1", "x", 7)
        runCurrent()

        assertEquals(null, store.get("k1"))
    }

    // --- roomMessages 加上 WebSocket 事件 ---

    private fun msgBy(id: Long, userId: Long?) = Message(id, userId, "u", "m$id")

    private fun dtoBy(id: Long, userId: Long?) = MessageDto(id, userId, "u", "m$id")

    private fun successBy(vararg pairs: Pair<Long, Long?>) =
        RoomMessagesState.Loaded(pairs.map { (id, userId) -> msgBy(id, userId) })

    // 測試要的東西：repo、fake source、api、收到的結果
    private class WsSetup(
        val repo: MessageRepositoryImpl,
        val source: FakeRoomEventSource,
        val api: FakeMessageApi,
        val results: MutableList<RoomMessagesState>,
    )

    private fun kotlinx.coroutines.test.TestScope.startWs(
        api: FakeMessageApi,
        selfId: Long? = null,
        publicId: String = "p1",
    ): WsSetup {
        val source = FakeRoomEventSource()
        val repo = repo(api, source)
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages(publicId, selfId, emptyFlow()).toList(results) }
        runCurrent()
        return WsSetup(repo, source, api, results)
    }

    @Test
    fun roomMessages_subscribesRoomEventsWithPublicId() = runTest {
        val ws = startWs(FakeMessageApi(), publicId = "abc")

        assertEquals(listOf("abc"), ws.source.subscribedIds)
    }

    // 新的 collector 不靠 JoinOk 也不會漏：先訂閱 WS frame 再抓歷史，之間的訊息都在 GET 範圍內，之後的由 socket 送來
    @Test
    fun roomMessages_subscribesRoomEventsBeforeInitialHistoryGet() = runTest {
        val source = FakeRoomEventSource()
        val api = FakeMessageApi()
        var subscribedAtFirstHistory: Boolean? = null
        api.historyCallOverrides[1] = {
            subscribedAtFirstHistory = source.flows.lastOrNull()?.let { it.subscriptionCount.value > 0 } ?: false
            ApiResult.Success(emptyList())
        }
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo(api, source).roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        assertEquals(true, subscribedAtFirstHistory)
    }

    @Test
    fun roomMessages_newMessageAfterHistory_appears() = runTest {
        val ws = startWs(FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1)))))

        ws.source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()

        // 只比 list：新訊息的 emission 還會帶 effects（下一個測試驗）
        assertEquals(success(1, 2).messages, (ws.results.last() as RoomMessagesState.Loaded).messages)
    }

    // 新的即時訊息：這次 emission 帶 Launch
    @Test
    fun roomMessages_newMessageAfterHistory_emissionCarriesLaunch() = runTest {
        val ws = startWs(FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1)))))

        ws.source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()

        assertEquals(
            listOf<DanmakuEffect>(DanmakuEffect.Launch(msg(2))),
            (ws.results.last() as RoomMessagesState.Loaded).effects,
        )
    }

    @Test
    fun roomMessages_newMessageSameIdAsSent_oneCopy() = runTest {
        val ws = startWs(
            FakeMessageApi(
                historyResult = ApiResult.Success(listOf(dto(1))),
                sendResult = ApiResult.Success(dto(5)),
            )
        )

        launch { ws.repo.send("p1", "x", 7) }
        runCurrent()
        ws.source.emit(ServerFrame.NewMessage(msg(5)))
        runCurrent()

        assertEquals(success(1, 5).messages, (ws.results.last() as RoomMessagesState.Loaded).messages)
    }

    @Test
    fun roomMessages_userHiddenOther_removesTheirMessages() = runTest {
        val ws = startWs(
            FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(1, 7), dtoBy(2, 42)))),
            selfId = 7,
        )

        ws.source.emit(ServerFrame.UserHidden(42))
        runCurrent()

        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7))).messages, messagesOf(ws.results.last()))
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

        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7), msgBy(2, 42))).messages, messagesOf(ws.results.last()))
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

        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(2, 42))).messages, messagesOf(ws.results.last()))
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
        assertEquals(success(1, 2, 3).messages, messagesOf(ws.results.last()))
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
        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7), msgBy(3, 8))).messages, messagesOf(ws.results.last()))

        ws.source.emit(ServerFrame.UserHidden(42))
        runCurrent()
        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7), msgBy(3, 8))).messages, messagesOf(ws.results.last()))

        gate.complete(Unit)
        runCurrent()

        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7), msgBy(3, 8))).messages, messagesOf(ws.results.last()))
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
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        source.emit(ServerFrame.UserHidden(42))
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(RoomMessagesState.Loaded(listOf(msgBy(1, 7))).messages, messagesOf(results.last()))
    }

    // 第一次歷史很慢時收到新訊息：歷史回來之後，那則訊息在 list 裡
    @Test
    fun roomMessages_firstHistorySlow_newMessageBeforeReturn_inListAfterHistory() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeRoomEventSource()
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))), historyGate = gate)
        val repo = repo(api, source)
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()

        source.emit(ServerFrame.NewMessage(msg(2)))
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(success(1, 2).messages, messagesOf(results.last()))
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
        assertEquals(success(1, 2).messages, messagesOf(ws.results.last()))
    }

    // 規則：漏掉 user_hidden（沒收到 frame）時，resync 重抓的歷史沒有他的訊息，list 就要移除
    @Test
    fun roomMessages_resyncRefetchWithoutMissedUsersMessage_dropsIt() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dtoBy(4, 7), dtoBy(3, 99), dtoBy(2, 42), dtoBy(1, 7))))
        val ws = startWs(api, selfId = 99)
        assertEquals(successBy(1L to 7L, 2L to 42L, 3L to 99L, 4L to 7L).messages, messagesOf(ws.results.last()))

        api.currentHistoryResult = ApiResult.Success(listOf(dtoBy(4, 7), dtoBy(1, 7)))
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS)
        runCurrent()

        assertEquals(2, api.historyCalls)
        // 自己的訊息（3）留著，別人的（2）移除
        assertEquals(successBy(1L to 7L, 3L to 99L, 4L to 7L).messages, messagesOf(ws.results.last()))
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

    // resync 的 GET 還在途中時又收到 resync：在途中的 GET 會被取消，一個延遲後由新的 GET 取代（共 3 次）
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

        assertEquals(success(1, 2).messages, messagesOf(ws.results.last()))
        assertEquals(1, api.historyCalls)
    }

    // collect 被取消時，已排程還沒開始的 resync 重抓不能再執行
    @Test
    fun roomMessages_collectorCancelledWhileResyncScheduled_noFetch() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val source = FakeRoomEventSource()
        val repo = repo(api, source)
        val job = launch { repo.roomMessages("p1", null, emptyFlow()).toList(mutableListOf()) }
        runCurrent()

        source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        job.cancel()
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS * 2)
        runCurrent()

        assertEquals(1, api.historyCalls)
    }

    // 延遲期間內又收到 resync：重新計時，最後一個 resync 之後才抓（第一個 resync 起算 800 + 延遲 - 1 ms 還沒抓、再 1 ms 才抓）
    @Test
    fun roomMessages_resyncDuringDelay_restartsDelay() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)

        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(800)
        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(RESYNC_DELAY_MS - 1)
        runCurrent()
        assertEquals(1, api.historyCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.historyCalls)

        advanceTimeBy(RESYNC_DELAY_MS * 2)
        runCurrent()
        assertEquals(2, api.historyCalls)
    }

    // resync 等待期間收到 JoinOk：取消等待、馬上抓一次，之後不會再多抓
    @Test
    fun roomMessages_joinOkDuringResyncDelay_fetchesOnceImmediately() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Success(listOf(dto(1))))
        val ws = startWs(api)

        ws.source.emit(ServerFrame.Resync("p1"))
        runCurrent()
        advanceTimeBy(1_000)
        ws.source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()
        assertEquals(2, api.historyCalls)

        advanceTimeBy(RESYNC_DELAY_MS * 2)
        runCurrent()
        assertEquals(2, api.historyCalls)
    }

    // 第一次 GET 還在途中時收到 JoinOk：第一次的結果（即使是失敗）被丟棄，不會 emit，list 以第二次為準
    @Test
    fun roomMessages_joinOkWhileFirstHistoryInFlight_firstResultDiscarded() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = {
            gate.await()
            ApiResult.Failure(ApiError.NetworkError)
        }
        api.historyCallOverrides[2] = { ApiResult.Success(listOf(dto(2))) }
        val ws = startWs(api)

        ws.source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()
        assertEquals(success(2).messages, messagesOf(ws.results.last()))

        gate.complete(Unit)
        runCurrent()

        assertTrue(ws.results.none { it is RoomMessagesState.Failed })
        assertEquals(success(2).messages, messagesOf(ws.results.last()))
        assertEquals(2, api.historyCalls)
    }

    // --- 抓歷史的重試：NetworkError / Unavailable / RateLimited 才重試，第一次之後最多重試 3 次（最多 4 次 GET）；
    // RateLimited 等 Retry-After＋jitter，其他兩種等 config.backoff(第幾次) ---

    private fun netFail(): suspend () -> ApiResult<List<MessageDto>> = { ApiResult.Failure(ApiError.NetworkError) }

    private fun kotlinx.coroutines.test.TestScope.collectRoom(repo: MessageRepositoryImpl): MutableList<RoomMessagesState> {
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", null, emptyFlow()).toList(results) }
        runCurrent()
        return results
    }

    // 前兩次 NetworkError、第三次成功：中間的失敗不 emit，t=0 / 1s / 2s 各一次 GET，最後只 emit 成功的 list
    @Test
    fun roomMessages_historyNetworkErrorTwiceThenSuccess_emitsOnlyList() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = netFail()
        api.historyCallOverrides[2] = netFail()
        api.historyCallOverrides[3] = { ApiResult.Success(listOf(dto(1))) }
        val results = collectRoom(repo(api))
        assertEquals(1, api.historyCalls)
        assertTrue(results.isEmpty())

        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, api.historyCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.historyCalls)
        assertTrue(results.isEmpty())

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, api.historyCalls)
        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
    }

    // 4 次都失敗（第一次 + 3 次重試）：第 4 次（最後一次）失敗後不再等，馬上 emit Failed（t=3s），也不再多抓
    @Test
    fun roomMessages_historyFailsAllAttempts_emitsFailedRightAfterLastAttempt() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Failure(ApiError.NetworkError))
        val results = collectRoom(repo(api))

        advanceTimeBy(2_999)
        runCurrent()
        assertTrue(results.isEmpty())
        assertEquals(3, api.historyCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.Failed(ApiError.NetworkError)), results)
        assertEquals(4, api.historyCalls)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(4, api.historyCalls)
        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.Failed(ApiError.NetworkError)), results)
    }

    // Unavailable（503）也要重試
    @Test
    fun roomMessages_historyUnavailable_isRetried() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = { ApiResult.Failure(ApiError.Unavailable) }
        api.historyCallOverrides[2] = { ApiResult.Success(listOf(dto(1))) }
        val results = collectRoom(repo(api))

        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
        assertEquals(2, api.historyCalls)
    }

    // NotFound 不重試：馬上 emit，之後不再抓
    @Test
    fun roomMessages_historyNotFound_notRetried() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Failure(ApiError.Other("room_not_found")))
        val results = collectRoom(repo(api))
        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.NotFound), results)

        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(1, api.historyCalls)
        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.NotFound), results)
    }

    // 其他失敗（Unauthorized、Other）不重試：馬上 emit Failed，只抓一次
    @Test
    fun roomMessages_historyNonRetryableFailure_notRetried() = runTest {
        listOf(ApiError.Unauthorized, ApiError.Other("boom")).forEach { error ->
            val api = FakeMessageApi(historyResult = ApiResult.Failure(error))
            val results = collectRoom(repo(api))
            assertEquals(listOf<RoomMessagesState>(RoomMessagesState.Failed(error)), results)

            advanceTimeBy(10_000)
            runCurrent()

            assertEquals("calls for $error", 1, api.historyCalls)
        }
    }

    private fun rateLimited(seconds: Int): suspend () -> ApiResult<List<MessageDto>> =
        { ApiResult.Failure(ApiError.RateLimited(seconds)) }

    // 429 後等滿 Retry-After＋jitter 才重抓，中間不 emit Failed
    @Test
    fun roomMessages_historyRateLimitedThenSuccess_waitsRetryAfterPlusJitter() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = rateLimited(5)
        api.historyCallOverrides[2] = { ApiResult.Success(listOf(dto(1))) }
        val results = collectRoom(repo(api))

        advanceTimeBy(5_000 + RATE_LIMIT_JITTER_MS - 1)
        runCurrent()
        assertEquals(1, api.historyCalls)
        assertTrue(results.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.historyCalls)
        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
    }

    // 每次都 429：同樣最多 4 次 GET，之後 emit Failed(RateLimited)
    @Test
    fun roomMessages_historyRateLimitedAllAttempts_emitsFailedAfterMaxRetries() = runTest {
        val api = FakeMessageApi(historyResult = ApiResult.Failure(ApiError.RateLimited(5)))
        val results = collectRoom(repo(api))

        advanceTimeBy(3 * (5_000 + RATE_LIMIT_JITTER_MS) - 1)
        runCurrent()
        assertEquals(3, api.historyCalls)
        assertTrue(results.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(4, api.historyCalls)
        assertEquals(listOf<RoomMessagesState>(RoomMessagesState.Failed(ApiError.RateLimited(5))), results)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(4, api.historyCalls)
    }

    // 429 和 NetworkError 交錯：各用各的等待（5 秒＋jitter，然後 backoff 1 秒）
    @Test
    fun roomMessages_historyRateLimitedThenNetworkError_usesEachWait() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = rateLimited(5)
        api.historyCallOverrides[2] = netFail()
        api.historyCallOverrides[3] = { ApiResult.Success(listOf(dto(1))) }
        val results = collectRoom(repo(api))

        advanceTimeBy(5_000 + RATE_LIMIT_JITTER_MS - 1)
        runCurrent()
        assertEquals(1, api.historyCalls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, api.historyCalls)

        advanceTimeBy(999)
        runCurrent()
        assertEquals(2, api.historyCalls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, api.historyCalls)
        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
    }

    // 429 等待期間收到 JoinOk：舊的重試被取消，由新請求取代
    @Test
    fun roomMessages_joinOkDuringRateLimitWait_cancelsOldRetry() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = rateLimited(5)
        api.historyCallOverrides[2] = { ApiResult.Success(listOf(dto(1))) }
        val source = FakeRoomEventSource()
        val results = collectRoom(repo(api, source))

        advanceTimeBy(500)
        source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()
        assertEquals(2, api.historyCalls)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, api.historyCalls)
        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
    }

    // JoinOk 觸發的抓取也要重試：第 2 次 GET（JoinOk 的第一次）失敗、第 3 次成功，只 emit 合併後的 list
    @Test
    fun roomMessages_joinOkFetch_isRetried() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = { ApiResult.Success(listOf(dto(1))) }
        api.historyCallOverrides[2] = netFail()
        api.historyCallOverrides[3] = { ApiResult.Success(listOf(dto(2))) }
        val source = FakeRoomEventSource()
        val results = collectRoom(repo(api, source))

        source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(success(1, 2).messages, messagesOf(results.last()))
        assertTrue(results.none { it is RoomMessagesState.Failed })
        assertEquals(3, api.historyCalls)
    }

    // 每次重試之間呼叫 config.backoff 的參數：第 2 次前傳 0、第 3 次前傳 1、第 4 次前傳 2（從 0 起算）；最後一次失敗後不再呼叫
    @Test
    fun roomMessages_historyRetry_backoffCalledWithAttempt0To2() = runTest {
        val attempts = mutableListOf<Int>()
        val config = testConfig.copy(backoff = { attempt -> attempts += attempt; 1_000L })
        val api = FakeMessageApi(historyResult = ApiResult.Failure(ApiError.NetworkError))
        val repo = repo(api, config = config)
        collectRoom(repo)

        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(listOf(0, 1, 2), attempts)
    }

    // 退避等待期間收到 JoinOk：舊的重試被取消（不會再抓第 3 次、也不 emit Failed），由 JoinOk 的新請求取代
    @Test
    fun roomMessages_joinOkDuringRetryBackoff_cancelsOldRetry() = runTest {
        val api = FakeMessageApi()
        api.historyCallOverrides[1] = netFail()
        api.historyCallOverrides[2] = { ApiResult.Success(listOf(dto(1))) }
        val source = FakeRoomEventSource()
        val results = collectRoom(repo(api, source))

        advanceTimeBy(500)
        source.emit(ServerFrame.JoinOk("p1"))
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(2, api.historyCalls)
        assertEquals(listOf(success(1).messages), results.map(::messagesOf))
    }

    // ---- 抓更舊的一頁（commands）----

    // server 的一頁：新的在前
    private fun page(ids: LongRange): ApiResult<List<MessageDto>> = ApiResult.Success(ids.reversed().map { dto(it) })

    // 只記最後一次的 Loaded；測試看它的 ids / 狀態
    private class OlderSetup(
        val api: FakeMessageApi,
        val source: FakeRoomEventSource,
        val commands: MutableSharedFlow<RoomMessagesCommand>,
        val results: MutableList<RoomMessagesState>,
        val job: Job,
    ) {
        val last get() = results.last() as RoomMessagesState.Loaded
        val ids get() = last.messages.map { it.id }
        val statuses get() = results.map { (it as RoomMessagesState.Loaded).olderLoadStatus }
    }

    // 開始 collect，第一次 GET 回傳 initialIds 那一頁
    private fun TestScope.startOlder(initialIds: LongRange = 901L..1000L): OlderSetup {
        val api = FakeMessageApi(historyResult = page(initialIds))
        val source = FakeRoomEventSource()
        val commands = MutableSharedFlow<RoomMessagesCommand>()
        val results = mutableListOf<RoomMessagesState>()
        val repo = repo(api, source)
        val job = backgroundScope.launch { repo.roomMessages("p1", null, commands).toList(results) }
        runCurrent()
        return OlderSetup(api, source, commands, results, job)
    }

    private fun TestScope.send(setup: OlderSetup, command: RoomMessagesCommand) {
        backgroundScope.launch { setup.commands.emit(command) }
        runCurrent()
    }

    // 讓第 call 次 history() 停住，直到 gate 完成才回傳 result
    private fun gated(api: FakeMessageApi, call: Int, result: ApiResult<List<MessageDto>>): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        api.historyCallOverrides[call] = {
            gate.await()
            result
        }
        return gate
    }

    @Test
    fun loadOlder_fetchesBeforeIdOnce_listGrows_statusLoadingThenIdle() = runTest {
        val setup = startOlder()
        val gate = gated(setup.api, 2, page(801L..900L))

        send(setup, RoomMessagesCommand.LoadOlder)

        assertEquals(listOf(null, 901L), setup.api.beforeIds)
        assertEquals(OlderLoadStatus.Loading, setup.last.olderLoadStatus)
        assertEquals((901L..1000L).toList(), setup.ids)

        gate.complete(Unit)
        runCurrent()

        assertEquals((801L..1000L).toList(), setup.ids)
        assertEquals(
            listOf(OlderLoadStatus.Idle, OlderLoadStatus.Loading, OlderLoadStatus.Idle),
            setup.statuses,
        )
        assertEquals(listOf(null, 901L), setup.api.beforeIds)
    }

    @Test
    fun loadOlder_threeTimesDuringOneRequest_oneGet() = runTest {
        val setup = startOlder()
        val gate = gated(setup.api, 2, page(801L..900L))

        repeat(3) { send(setup, RoomMessagesCommand.LoadOlder) }
        assertEquals(2, setup.api.historyCalls)

        gate.complete(Unit)
        runCurrent()

        // 被忽略的指令不能排隊、等第一個做完才補發
        assertEquals(2, setup.api.historyCalls)
        assertEquals((801L..1000L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_afterPreviousFinished_secondGet() = runTest {
        val setup = startOlder()
        setup.api.historyCallOverrides[2] = { page(801L..900L) }
        setup.api.historyCallOverrides[3] = { page(701L..800L) }

        send(setup, RoomMessagesCommand.LoadOlder)
        send(setup, RoomMessagesCommand.LoadOlder)

        assertEquals(listOf(null, 901L, 801L), setup.api.beforeIds)
        assertEquals((701L..1000L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_joinOkRefetchDuringRequest_bothApplied() = runTest {
        val setup = startOlder()
        val gate = gated(setup.api, 2, page(801L..900L))
        setup.api.historyCallOverrides[3] = { page(902L..1001L) }
        send(setup, RoomMessagesCommand.LoadOlder)

        backgroundScope.launch { setup.source.emit(ServerFrame.JoinOk("p1")) }
        runCurrent()
        assertEquals((901L..1001L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Loading, setup.last.olderLoadStatus)

        gate.complete(Unit)
        runCurrent()

        assertEquals((801L..1001L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)
    }

    @Test
    fun loadOlder_duringRefetch_bothApplied() = runTest {
        val setup = startOlder()
        val refetchGate = gated(setup.api, 2, page(902L..1001L))
        setup.api.historyCallOverrides[3] = { page(801L..900L) }
        backgroundScope.launch { setup.source.emit(ServerFrame.JoinOk("p1")) }
        runCurrent()

        send(setup, RoomMessagesCommand.LoadOlder)
        assertEquals((801L..1000L).toList(), setup.ids)

        refetchGate.complete(Unit)
        runCurrent()

        assertEquals((801L..1001L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_failsAfterRetries_listKept_thenWorksAgain() = runTest {
        val setup = startOlder()
        (2..5).forEach { setup.api.historyCallOverrides[it] = netFail() }
        setup.api.historyCallOverrides[6] = { page(801L..900L) }

        send(setup, RoomMessagesCommand.LoadOlder)
        advanceTimeBy(3_000)
        runCurrent()

        assertEquals(5, setup.api.historyCalls)
        assertEquals(OlderLoadStatus.Failed, setup.last.olderLoadStatus)
        assertEquals((901L..1000L).toList(), setup.ids)

        send(setup, RoomMessagesCommand.LoadOlder)

        assertEquals((801L..1000L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)
    }

    @Test
    fun loadOlder_roomNotFound_failedWithoutRetry_listKept() = runTest {
        val setup = startOlder()
        setup.api.historyCallOverrides[2] = { ApiResult.Failure(ApiError.Other("room_not_found")) }

        send(setup, RoomMessagesCommand.LoadOlder)
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(2, setup.api.historyCalls)
        assertEquals(OlderLoadStatus.Failed, setup.last.olderLoadStatus)
        assertEquals((901L..1000L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_rateLimited_waitsRetryAfterPlusJitter() = runTest {
        val setup = startOlder()
        setup.api.historyCallOverrides[2] = rateLimited(5)
        setup.api.historyCallOverrides[3] = { page(801L..900L) }

        send(setup, RoomMessagesCommand.LoadOlder)
        advanceTimeBy(5_000 + RATE_LIMIT_JITTER_MS - 1)
        runCurrent()
        assertEquals(2, setup.api.historyCalls)
        assertEquals(OlderLoadStatus.Loading, setup.last.olderLoadStatus)

        advanceTimeBy(1)
        runCurrent()

        assertEquals(listOf(null, 901L, 901L), setup.api.beforeIds)
        assertEquals((801L..1000L).toList(), setup.ids)
    }

    @Test
    fun returnToNewest_duringRequest_cancelsIt_statusIdle_limitBackTo500() = runTest {
        // list 一開始就有 500 則：上限放寬後能長到 501，回到 500 才看得出上限改回來了
        val setup = startOlder(501L..1000L)
        var cancelled = false
        val gate = CompletableDeferred<Unit>()
        setup.api.historyCallOverrides[2] = {
            try {
                gate.await()
            } finally {
                cancelled = !gate.isCompleted
            }
            page(401L..500L)
        }
        send(setup, RoomMessagesCommand.LoadOlder)
        backgroundScope.launch { setup.source.emit(ServerFrame.NewMessage(msg(1001))) }
        runCurrent()
        assertEquals((501L..1001L).toList(), setup.ids)

        send(setup, RoomMessagesCommand.ReturnToNewest)

        assertTrue(cancelled)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)
        assertEquals((502L..1001L).toList(), setup.ids)

        gate.complete(Unit)
        runCurrent()

        assertEquals((502L..1001L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_collectorCancelled_requestCancelled() = runTest {
        val setup = startOlder()
        var cancelled = false
        setup.api.historyCallOverrides[2] = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        send(setup, RoomMessagesCommand.LoadOlder)
        assertEquals(2, setup.api.historyCalls)

        setup.job.cancel()
        runCurrent()

        assertTrue(cancelled)
    }

    // ---- Has-More header ----

    private suspend fun TestScope.canLoadOlderWith(header: String?, result: ApiResult<List<MessageDto>>): Boolean {
        val api = FakeMessageApi(historyResult = result)
        api.hasMoreHeader = header
        return (repo(api).history("p1") as RoomMessagesState.Loaded).canLoadOlder
    }

    @Test
    fun history_hasMoreHeader_decidesCanLoadOlder() = runTest {
        assertEquals(false, canLoadOlderWith("false", page(1L..3L)))
        assertEquals(true, canLoadOlderWith("true", ApiResult.Success(emptyList())))
    }

    // 沒有 header（舊版 server）或值不是剛好 true / false：看這一頁是不是空的
    @Test
    fun history_hasMoreHeaderMissingOrOdd_fallsBackToPageNotEmpty() = runTest {
        listOf(null, "TRUE", "1", "").forEach { header ->
            assertEquals("header $header", true, canLoadOlderWith(header, page(1L..3L)))
            assertEquals("header $header", false, canLoadOlderWith(header, ApiResult.Success(emptyList())))
        }
    }

    // 進房的第一頁也照 header
    @Test
    fun roomMessages_firstPageHeaderFalse_cannotLoadOlder() = runTest {
        val api = FakeMessageApi(historyResult = page(1L..3L))
        api.hasMoreHeader = "false"

        val results = collectRoom(repo(api))
        runCurrent()

        assertEquals(false, (results.single() as RoomMessagesState.Loaded).canLoadOlder)
    }

    // ---- 往前抓的起點由 data 層決定 ----

    // 重新訂閱（例如換帳號）後歷史很慢：這時畫面要舊頁不能發 request；歷史回來後從新 list 的起點抓
    @Test
    fun loadOlder_whileResubscribedHistoryIsSlow_noRequestUntilListExists() = runTest {
        val api = FakeMessageApi(historyResult = page(901L..1000L))
        val commands = MutableSharedFlow<RoomMessagesCommand>()
        val repo = repo(api)
        val first = backgroundScope.launch { repo.roomMessages("p1", null, commands).collect {} }
        runCurrent()
        first.cancel()
        runCurrent()

        val gate = gated(api, 2, page(1101L..1200L))
        api.historyCallOverrides[3] = { page(1001L..1100L) }
        val results = mutableListOf<RoomMessagesState>()
        backgroundScope.launch { repo.roomMessages("p1", 7, commands).toList(results) }
        runCurrent()
        backgroundScope.launch { commands.emit(RoomMessagesCommand.LoadOlder) }
        runCurrent()
        assertEquals(listOf<Long?>(null, null), api.beforeIds)

        gate.complete(Unit)
        runCurrent()
        backgroundScope.launch { commands.emit(RoomMessagesCommand.LoadOlder) }
        runCurrent()

        assertEquals(listOf(null, null, 1101L), api.beforeIds)
        assertEquals((1001L..1200L).toList(), messagesOf(results.last()).map { it.id })
    }

    // list 剛好 500 則，要舊頁的指令套用前先進來一則新訊息（最舊的 501 被裁掉）：不能留缺口
    @Test
    fun loadOlder_liveMessageTrimsOldestJustBefore_noGap() = runTest {
        val setup = startOlder(501L..1000L)
        setup.api.historyCallOverrides[2] = { page(402L..501L) }
        backgroundScope.launch { setup.source.emit(ServerFrame.NewMessage(msg(1001))) }
        runCurrent()

        send(setup, RoomMessagesCommand.LoadOlder)

        assertEquals(listOf(null, 502L), setup.api.beforeIds)
        assertEquals((402L..1001L).toList(), setup.ids)
    }

    @Test
    fun loadOlder_wholePageFilteredOut_nextRequestGoesFurtherBack() = runTest {
        val setup = startOlder()
        backgroundScope.launch { setup.source.emit(ServerFrame.UserHidden(2)) }
        runCurrent()
        setup.api.historyCallOverrides[2] = {
            ApiResult.Success((900L downTo 801L).map { dtoBy(it, 2) })
        }
        setup.api.historyCallOverrides[3] = { page(701L..800L) }

        send(setup, RoomMessagesCommand.LoadOlder)
        assertEquals((901L..1000L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)

        send(setup, RoomMessagesCommand.LoadOlder)

        assertEquals(listOf(null, 901L, 801L), setup.api.beforeIds)
        assertEquals((701L..800L).toList() + (901L..1000L).toList(), setup.ids)
    }

    // 兩個指令緊接著下：就算舊頁的 GET 還是發出去了，結果也不能接上
    @Test
    fun returnToNewest_rightAfterLoadOlder_pageNotApplied() = runTest {
        val setup = startOlder()
        val gate = gated(setup.api, 2, page(801L..900L))

        backgroundScope.launch {
            setup.commands.emit(RoomMessagesCommand.LoadOlder)
            setup.commands.emit(RoomMessagesCommand.ReturnToNewest)
        }
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals((901L..1000L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)
    }

    // 三個指令一起下會發出兩個同一頁的 request：舊的那個失敗不能蓋掉新的那個的結果
    @Test
    fun loadOlder_returnToNewest_loadOlderTogether_firstFails_secondPageApplied() = runTest {
        val setup = startOlder()
        val first = gated(setup.api, 2, ApiResult.Failure(ApiError.Other("room_not_found")))
        val second = gated(setup.api, 3, page(801L..900L))

        backgroundScope.launch {
            setup.commands.emit(RoomMessagesCommand.LoadOlder)
            setup.commands.emit(RoomMessagesCommand.ReturnToNewest)
            setup.commands.emit(RoomMessagesCommand.LoadOlder)
        }
        runCurrent()
        assertEquals(listOf(null, 901L, 901L), setup.api.beforeIds)
        first.complete(Unit)
        runCurrent()
        second.complete(Unit)
        runCurrent()

        assertEquals((801L..1000L).toList(), setup.ids)
        assertEquals(OlderLoadStatus.Idle, setup.last.olderLoadStatus)
    }
}
