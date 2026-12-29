package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.local.InMemoryPendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.Message
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

// MessageDeliverer 的規格：launchDeliver(key) 在 app scope 送出那筆紀錄（帶紀錄上帳號的 AccountTag），依結果更新：
//   | ApiResult                                  | → 待送紀錄 / sentMessages                          |
//   | Success(dto)                               | 先 emit SentMessage(publicId, message)，再移除紀錄  |
//   | Failure(Other(code)) 且 code 以 "content_" 開頭 | 紀錄變 Failed(InvalidContent(code))             |
//   | Failure(Other("room_not_found"))           | Failed(RoomNotFound)                               |
//   | Failure(RateLimited(s))                    | Failed(RateLimited(s))                             |
//   | 其他（Other("invalid_json")、Other(null)、Unauthorized、NetworkError、Unavailable） | Failed(Other(error)) |
//   找不到紀錄：不發 request、不 emit
//   sentMessages：沒有訂閱者時照樣送完；訂閱者很慢不能讓紀錄停在 Sending；每個訂閱者都收得到
@OptIn(ExperimentalCoroutinesApi::class)
class MessageDelivererTest {

    // app scope 用 backgroundScope：和真的 @ApplicationScope 一樣，不屬於呼叫端的 coroutine
    private fun TestScope.deliverer(
        api: MessageApi,
        store: PendingSendLocalDataSource = InMemoryPendingSendLocalDataSource(),
    ) = MessageDeliverer(api, store, backgroundScope)

    private fun sending(key: String, ownerUserId: Long = 7) =
        PendingSend(key, "p1", "hi", ownerUserId, PendingSendStatus.Sending)

    // 訂閱 sentMessages，回傳會持續長大的 list。
    // Unconfined：呼叫當下就訂閱好；emit 一發出就在同一個呼叫裡收下，才能比較先後
    private fun TestScope.collectSent(deliverer: MessageDeliverer): List<SentMessage> {
        val sent = mutableListOf<SentMessage>()
        val sentMessages = deliverer.sentMessages
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sentMessages.collect { sent += it }
        }
        return sent
    }

    // 放一筆 Sending 紀錄（key 固定 k1），跑完送出，回傳之後那筆紀錄的狀態；成功時紀錄已被移除 → null
    private suspend fun TestScope.sendAndSettle(result: ApiResult<MessageDto>): PendingSend? {
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(FakeMessageApi(sendResult = result), store)
        store.add(sending("k1"))
        deliverer.launchDeliver("k1")
        runCurrent()
        return store.get("k1")
    }

    private fun failed(error: SendError) = PendingSendStatus.Failed(error)

    private fun dto(id: Long) = MessageDto(id, 1, "u", "m$id")

    private fun sentIn(publicId: String, id: Long) = SentMessage(publicId, Message(id, 1, "u", "m$id"))

    // 帶 AccountTag(owner)：用按送出的帳號的 token，不是目前使用中的帳號
    @Test
    fun launchDeliver_attachesAccountTagOfOwner() = runTest {
        val api = FakeMessageApi()
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(api, store)
        store.add(sending("k1", ownerUserId = 42))

        deliverer.launchDeliver("k1")
        runCurrent()

        assertEquals(listOf(42L), api.sendOwners)
    }

    @Test
    fun deliver_success_removesRecord() = runTest {
        assertEquals(null, sendAndSettle(ApiResult.Success(MessageDto(9, 7, "jay", "hi"))))
    }

    // 成功：訂閱者要在紀錄移除「之前」就收到（短暫兩個都顯示，好過短暫兩個都沒有）
    @Test
    fun deliver_success_emitsSentBeforeRemovingRecord() = runTest {
        val gate = CompletableDeferred<Unit>()
        val inner = InMemoryPendingSendLocalDataSource()
        // 移除當下訂閱者已經收到的內容
        var sentWhenRemoved: List<SentMessage>? = null
        var sent: List<SentMessage> = emptyList()
        val store = object : PendingSendLocalDataSource by inner {
            override suspend fun remove(key: String) {
                sentWhenRemoved = sent.toList()
                inner.remove(key)
            }
        }
        val deliverer = deliverer(
            FakeMessageApi(sendResult = ApiResult.Success(dto(5)), sendGate = gate),
            store = store,
        )
        sent = collectSent(deliverer)

        inner.add(sending("k1"))
        deliverer.launchDeliver("k1")
        runCurrent()
        assertEquals(emptyList<SentMessage>(), sent)
        gate.complete(Unit)
        runCurrent()

        assertEquals(listOf(sentIn("p1", 5)), sentWhenRemoved)
    }

    @Test
    fun deliver_contentCodes_markFailedInvalidContent() = runTest {
        listOf("content_empty", "content_too_long", "content_invalid").forEach { code ->
            val store = InMemoryPendingSendLocalDataSource()
            val deliverer = deliverer(
                FakeMessageApi(sendResult = ApiResult.Failure(ApiError.Other(code))),
                store = store,
            )
            store.add(sending("k1"))
            deliverer.launchDeliver("k1")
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

    // 失敗時 sentMessages 不發出任何東西
    @Test
    fun deliver_failure_emitsNoSent() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError)), store)
        val sent = collectSent(deliverer)

        store.add(sending("k1"))
        deliverer.launchDeliver("k1")
        runCurrent()

        assertEquals(emptyList<SentMessage>(), sent)
    }

    @Test
    fun launchDeliver_withoutCollector_stillCompletes() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(FakeMessageApi(sendResult = ApiResult.Success(dto(5))), store)

        store.add(sending("k1"))
        deliverer.launchDeliver("k1")
        runCurrent()

        assertEquals(null, store.get("k1"))
    }

    // 訂閱者收到第一則後就卡住：之後送的紀錄照樣要移除，不能停在 Sending
    @Test
    fun launchDeliver_stuckSubscriber_recordsStillRemoved() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(FakeMessageApi(sendResult = ApiResult.Success(dto(5))), store)
        val sentMessages = deliverer.sentMessages
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sentMessages.collect { awaitCancellation() }
        }

        // 要超過 buffer 的 16 則，才測得到滿了丟舊的
        (1..20).map { "k$it" }.forEach { key ->
            store.add(sending(key))
            deliverer.launchDeliver(key)
        }
        runCurrent()

        assertEquals(emptyList<PendingSend>(), store.observe("p1").first())
    }

    // 兩個訂閱者（例如兩個房間畫面同時在收）都收得到同一則
    @Test
    fun sentMessages_twoSubscribers_bothReceive() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val deliverer = deliverer(FakeMessageApi(sendResult = ApiResult.Success(dto(5))), store)
        val first = collectSent(deliverer)
        val second = collectSent(deliverer)

        store.add(sending("k1"))
        deliverer.launchDeliver("k1")
        runCurrent()

        assertEquals(listOf(sentIn("p1", 5)), first)
        assertEquals(listOf(sentIn("p1", 5)), second)
    }

    // 找不到紀錄：不發 POST，sentMessages 也不發出任何東西
    @Test
    fun launchDeliver_unknownKey_postsNothingAndEmitsNothing() = runTest {
        val api = FakeMessageApi()
        val deliverer = deliverer(api)
        val sent = collectSent(deliverer)

        deliverer.launchDeliver("nope")
        runCurrent()

        assertEquals(emptyList<String>(), api.sendKeys)
        assertEquals(emptyList<SentMessage>(), sent)
    }
}
