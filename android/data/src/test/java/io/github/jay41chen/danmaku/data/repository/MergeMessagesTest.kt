package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.Message
import org.junit.Assert.assertEquals
import org.junit.Test

class MergeMessagesTest {
    private fun msg(id: Long, content: String = "m$id") = Message(id, 1L, "jay", content)

    @Test
    fun emptyAndEmpty_isEmpty() {
        assertEquals(emptyList<Message>(), mergeMessages(emptyList(), emptyList()))
    }

    // server 回傳新的在前，結果要由舊到新
    @Test
    fun incomingNewestFirst_resultIsAscending() {
        val result = mergeMessages(emptyList(), listOf(msg(3), msg(2), msg(1)))

        assertEquals(listOf(1L, 2L, 3L), result.map { it.id })
    }

    @Test
    fun duplicateId_incomingWinsAndAppearsOnce() {
        val result = mergeMessages(listOf(msg(1, "old"), msg(2)), listOf(msg(1, "new")))

        assertEquals(listOf(msg(1, "new"), msg(2)), result)
    }

    @Test
    fun disjointLists_unionSorted() {
        val result = mergeMessages(listOf(msg(5), msg(1)), listOf(msg(4), msg(2)))

        assertEquals(listOf(1L, 2L, 4L, 5L), result.map { it.id })
    }

    @Test
    fun overMax_keepsNewestMaxAscending() {
        val current = (1L..300L).map { msg(it) }
        val incoming = (301L..600L).map { msg(it) }

        val result = mergeMessages(current, incoming)

        assertEquals(MAX_MESSAGES, result.size)
        assertEquals((101L..600L).toList(), result.map { it.id })
    }

    @Test
    fun incomingEmpty_equalsCurrent() {
        val current = listOf(msg(1), msg(2))

        assertEquals(current, mergeMessages(current, emptyList()))
    }
}
