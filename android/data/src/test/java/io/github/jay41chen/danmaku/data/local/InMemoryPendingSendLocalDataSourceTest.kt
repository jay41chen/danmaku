package io.github.jay41chen.danmaku.data.local

import io.github.jay41chen.danmaku.domain.model.PendingSend
import io.github.jay41chen.danmaku.domain.model.PendingSendStatus
import io.github.jay41chen.danmaku.domain.model.SendMessageResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InMemoryPendingSendLocalDataSourceTest {
    private val source = InMemoryPendingSendLocalDataSource()

    private fun p(key: String, publicId: String = "p1", status: PendingSendStatus = PendingSendStatus.Sending) =
        PendingSend(key, publicId, "c-$key", 7, status)

    @Test
    fun add_thenGetAndObserve() = runTest {
        source.add(p("k1"))

        assertEquals(p("k1"), source.get("k1"))
        assertEquals(listOf(p("k1")), source.observe("p1").first())
    }

    @Test
    fun get_unknown_isNull() = runTest {
        assertNull(source.get("nope"))
    }

    // observe 只給那間房的，順序是加入順序
    @Test
    fun observe_filtersByRoom_keepsInsertionOrder() = runTest {
        source.add(p("k1", "p1"))
        source.add(p("k2", "p2"))
        source.add(p("k3", "p1"))

        assertEquals(listOf("k1", "k3"), source.observe("p1").first().map { it.key })
        assertEquals(listOf("k2"), source.observe("p2").first().map { it.key })
        assertEquals(emptyList<PendingSend>(), source.observe("p3").first())
    }

    @Test
    fun updateStatus_changesOnlyThatKey() = runTest {
        source.add(p("k1"))
        source.add(p("k2"))
        val failed = PendingSendStatus.Failed(SendMessageResult.RoomNotFound)

        source.updateStatus("k1", failed)

        assertEquals(failed, source.get("k1")?.status)
        assertEquals(PendingSendStatus.Sending, source.get("k2")?.status)
    }

    @Test
    fun updateStatus_unknownKey_doesNothing() = runTest {
        source.add(p("k1"))

        source.updateStatus("nope", PendingSendStatus.Failed(SendMessageResult.RoomNotFound))

        assertEquals(listOf(p("k1")), source.observe("p1").first())
    }

    @Test
    fun remove_removesOnlyThatKey() = runTest {
        source.add(p("k1"))
        source.add(p("k2"))

        source.remove("k1")
        source.remove("nope")

        assertEquals(listOf("k2"), source.observe("p1").first().map { it.key })
    }

    // 多個 thread 同時 add 不會互相蓋掉（update 是原子的）
    @Test
    fun add_concurrently_keepsAll() = runTest {
        withContext(Dispatchers.Default) {
            (1..200).map { i -> async { source.add(p("k$i")) } }.awaitAll()
        }

        assertEquals(200, source.observe("p1").first().size)
    }

    @Test
    fun markSendingIfFailed_failed_returnsTrueAndGoesSending() = runTest {
        source.add(p("k1", status = PendingSendStatus.Failed(SendMessageResult.RoomNotFound)))

        assertTrue(source.markSendingIfFailed("k1"))
        assertEquals(PendingSendStatus.Sending, source.get("k1")?.status)
    }

    @Test
    fun markSendingIfFailed_sending_returnsFalseAndUnchanged() = runTest {
        source.add(p("k1"))

        assertFalse(source.markSendingIfFailed("k1"))
        assertEquals(p("k1"), source.get("k1"))
    }

    @Test
    fun markSendingIfFailed_unknownKey_returnsFalse() = runTest {
        source.add(p("k1"))

        assertFalse(source.markSendingIfFailed("nope"))
        assertEquals(listOf(p("k1")), source.observe("p1").first())
    }

    // 同一筆 Failed 紀錄被很多個 thread 同時搶：每一輪只有一個拿到 true（compare-and-set）
    @Test
    fun markSendingIfFailed_concurrently_exactlyOneWins() = runTest {
        withContext(Dispatchers.Default) {
            repeat(300) { round ->
                val key = "k$round"
                source.add(p(key, status = PendingSendStatus.Failed(SendMessageResult.RoomNotFound)))
                val results = (1..8).map { async { source.markSendingIfFailed(key) } }.awaitAll()
                assertEquals("round $round", 1, results.count { it })
            }
        }
    }
}
