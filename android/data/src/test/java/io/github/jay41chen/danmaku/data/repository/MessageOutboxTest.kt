package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.data.di.IdempotencyKeyGenerator
import io.github.jay41chen.danmaku.data.local.InMemoryPendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.local.PendingSendLocalDataSource
import io.github.jay41chen.danmaku.data.remote.MessageApi
import io.github.jay41chen.danmaku.data.remote.dto.MessageDto
import io.github.jay41chen.danmaku.domain.model.ApiError
import io.github.jay41chen.danmaku.domain.model.ApiResult
import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.SendError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

// MessageOutbox 的規格（送出結果與 sentMessages 的規格在 MessageDelivererTest）：
//   | 呼叫                            | → 結果                                       |
//   | send                            | 建立 Sending 紀錄（新的 key）並開始送         |
//   | resend：紀錄存在且 Failed       | 改回 Sending，用同一個 key、原帳號再送        |
//   | resend：不存在或 Sending        | 不發 request                                 |
//   | discard                         | 移除紀錄；找不到就什麼都不做                 |
//   | pendingSends(publicId, userId)  | 只給這間房、這個帳號的；userId = null 是空的 |
//   呼叫端的 coroutine 被取消時，送出照樣跑完
@OptIn(ExperimentalCoroutinesApi::class)
class MessageOutboxTest {

    // app scope 用 backgroundScope：和真的 @ApplicationScope 一樣，不屬於呼叫 send 的那個 coroutine
    private fun TestScope.outbox(
        api: MessageApi,
        store: PendingSendLocalDataSource = InMemoryPendingSendLocalDataSource(),
        keys: IdempotencyKeyGenerator = FixedKeys("k1", "k2", "k3"),
        scope: CoroutineScope = backgroundScope,
    ) = MessageOutbox(store, keys, MessageDeliverer(api, store, scope))

    private fun failed(error: SendError) = PendingSendStatus.Failed(error)

    private fun dto(id: Long) = MessageDto(id, 1, "u", "m$id")

    // send 馬上建立 Sending 紀錄（用產生的 key），並帶著 Idempotency-Key 送出；content 不 trim
    @Test
    fun send_addsSendingRecordAndPostsWithKey() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendGate = gate)
        val outbox = outbox(api, store = store)

        outbox.send("abc", "  hi  ", 7)
        runCurrent()

        assertEquals(
            listOf(PendingSend("k1", "abc", "  hi  ", 7, PendingSendStatus.Sending)),
            outbox.pendingSends("abc", 7).first(),
        )
        assertEquals(listOf("k1"), api.sendKeys)
        assertEquals(listOf("abc" to "  hi  "), api.sendRequests)
    }

    // 每次 send 用新的 key
    @Test
    fun send_twice_usesDifferentKeys() = runTest {
        val api = FakeMessageApi()
        val outbox = outbox(api)

        outbox.send("p1", "a", 7)
        outbox.send("p1", "b", 7)
        runCurrent()

        assertEquals(listOf("k1", "k2"), api.sendKeys)
    }

    // pendingSends 只給這間房的
    @Test
    fun pendingSends_onlyThatRoom() = runTest {
        val gate = CompletableDeferred<Unit>()
        val outbox = outbox(FakeMessageApi(sendGate = gate))

        outbox.send("p1", "a", 7)
        outbox.send("p2", "b", 7)
        runCurrent()

        assertEquals(listOf("k1"), outbox.pendingSends("p1", 7).first().map { it.key })
        assertEquals(listOf("k2"), outbox.pendingSends("p2", 7).first().map { it.key })
    }

    // pendingSends 只給這個帳號的；null（訪客）= 空
    @Test
    fun pendingSends_filtersByOwner_nullIsEmpty() = runTest {
        val gate = CompletableDeferred<Unit>()
        val outbox = outbox(FakeMessageApi(sendGate = gate))

        outbox.send("p1", "a", 7)
        outbox.send("p1", "b", 8)
        runCurrent()

        assertEquals(listOf("k1"), outbox.pendingSends("p1", 7).first().map { it.key })
        assertEquals(listOf("k2"), outbox.pendingSends("p1", 8).first().map { it.key })
        assertEquals(emptyList<PendingSend>(), outbox.pendingSends("p1", 99).first())
        assertEquals(emptyList<PendingSend>(), outbox.pendingSends("p1", null).first())
    }

    // 重送也用原本的帳號（「切換帳號」後 resend 仍是 owner）
    @Test
    fun resend_afterSwitchingAccount_stillUsesOwnerTag() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val outbox = outbox(api, store = store)
        outbox.send("p1", "hi", 42)
        runCurrent()
        // 帳號 99 此刻是目前使用者，看不到這筆；但 key 直接 resend 時仍用 owner 的 tag
        assertEquals(emptyList<PendingSend>(), outbox.pendingSends("p1", 99).first())

        outbox.resend("k1")
        runCurrent()

        assertEquals(listOf(42L, 42L), api.sendOwners)
    }

    // resend：Failed 的紀錄用同一個 key 再送，並且先變 Sending
    @Test
    fun resend_failedRecord_reusesKeyAndGoesSending() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val outbox = outbox(api, store = store)
        outbox.send("p1", "hi", 7)
        runCurrent()
        assertEquals(failed(SendError.Other(ApiError.NetworkError)), store.get("k1")?.status)
        val gate = CompletableDeferred<Unit>()
        val api2 = FakeMessageApi(sendGate = gate)
        val resendOutbox = outbox(api2, store = store)

        resendOutbox.resend("k1")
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
        val outbox = outbox(api, store = store)
        outbox.send("p1", "hi", 7)
        runCurrent()
        api.currentSendResult = ApiResult.Failure(ApiError.RateLimited(5))

        outbox.resend("k1")
        runCurrent()

        assertEquals(failed(SendError.RateLimited(5)), store.get("k1")?.status)
        assertEquals(listOf("k1", "k1"), api.sendKeys)
    }

    // 不存在的 key、或不是 Failed（還在 Sending）：什麼都不做、不發 request
    @Test
    fun resend_unknownOrSendingKey_doesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeMessageApi(sendGate = gate)
        val outbox = outbox(api)
        outbox.send("p1", "hi", 7)
        runCurrent()
        assertEquals(listOf("k1"), api.sendKeys)

        outbox.resend("nope")
        outbox.resend("k1")
        runCurrent()

        assertEquals(listOf("k1"), api.sendKeys)
        assertEquals(listOf(PendingSendStatus.Sending), outbox.pendingSends("p1", 7).first().map { it.status })
    }

    // 連續兩次 resend 同一筆 Failed 紀錄：只有第一次拿到「Failed → Sending」，只發一個 POST
    @Test
    fun resend_twiceBackToBack_postsOnce() = runTest {
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val outbox = outbox(api, store = store)
        outbox.send("p1", "hi", 7)
        runCurrent()
        assertEquals(listOf("k1"), api.sendKeys)

        outbox.resend("k1")
        outbox.resend("k1")
        runCurrent()

        assertEquals(listOf("k1", "k1"), api.sendKeys)
    }

    // 兩個 coroutine 同時 resend，store 的讀寫真的會 suspend（模擬 Room）：還是只能多發一個 POST
    @Test
    fun resend_concurrentWithSuspendingStore_postsOnce() = runTest {
        val inner = InMemoryPendingSendLocalDataSource()
        val store = object : PendingSendLocalDataSource by inner {
            override suspend fun get(key: String): PendingSend? {
                yield()
                val pending = inner.get(key)
                yield()
                return pending
            }

            override suspend fun markFailed(key: String, error: SendError) {
                yield()
                inner.markFailed(key, error)
                yield()
            }

            // 前後會 suspend，但檢查和修改交給 inner，仍然是同一步
            override suspend fun markSendingIfFailed(key: String): Boolean {
                yield()
                val changed = inner.markSendingIfFailed(key)
                yield()
                return changed
            }
        }
        val api = FakeMessageApi(sendResult = ApiResult.Failure(ApiError.NetworkError))
        val outbox = outbox(api, store = store)
        outbox.send("p1", "hi", 7)
        runCurrent()
        assertEquals(failed(SendError.Other(ApiError.NetworkError)), inner.get("k1")?.status)
        // 重送會成功：紀錄不會又變回 Failed，讓比較晚的那個 resend 合理地再送一次
        api.currentSendResult = ApiResult.Success(dto(5))

        launch { outbox.resend("k1") }
        launch { outbox.resend("k1") }
        runCurrent()

        assertEquals(listOf("k1", "k1"), api.sendKeys)
    }

    // 呼叫端的 coroutine 被取消（例如離開房間）：POST 照樣跑完、紀錄照樣被移除
    @Test
    fun send_callerCancelled_deliveryStillCompletes() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = InMemoryPendingSendLocalDataSource()
        val api = FakeMessageApi(sendResult = ApiResult.Success(dto(5)), sendGate = gate)
        val outbox = outbox(api, store = store)
        val caller = launch { outbox.send("p1", "hi", 7) }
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
        val outbox = outbox(FakeMessageApi(sendGate = gate))
        outbox.send("p1", "hi", 7)
        runCurrent()

        outbox.discard("k1")

        assertEquals(emptyList<PendingSend>(), outbox.pendingSends("p1", 7).first())
    }

    @Test
    fun discard_unknownKey_doesNothing() = runTest {
        val outbox = outbox(FakeMessageApi(sendGate = CompletableDeferred()))
        outbox.send("p1", "hi", 7)
        runCurrent()

        outbox.discard("nope")

        assertEquals(listOf("k1"), outbox.pendingSends("p1", 7).first().map { it.key })
    }
}
