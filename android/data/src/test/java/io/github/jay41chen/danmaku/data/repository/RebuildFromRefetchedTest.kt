package io.github.jay41chen.danmaku.data.repository

import io.github.jay41chen.danmaku.domain.model.Message
import org.junit.Assert.assertEquals
import org.junit.Test

// rebuildFromRefetched 的規格見 MessageMerge.kt；以下 id 後面的 u 是 userId，沒指定就是 7
class RebuildFromRefetchedTest {

    private fun msg(id: Long, userId: Long? = 7) = Message(id, userId, "u", "m$id")

    private fun ids(list: List<Message>) = list.map { it.id }

    // 規則：範圍內、不在歷史裡的訊息不補回來
    @Test
    fun inRangeAbsent_isNotAddedBack() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2, 42), msg(3)),
            refetched = listOf(msg(3), msg(1)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 3L), ids(result))
    }

    // 規則：比歷史最大 id 還新的訊息保留
    @Test
    fun newerThanHistoryMax_isKept() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2), msg(3), msg(5, 42)),
            refetched = listOf(msg(3), msg(2), msg(1)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 2L, 3L, 5L), ids(result))
    }

    // 規則：比歷史最小 id 還舊的訊息保留
    @Test
    fun olderThanHistoryMin_isKept() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1, 42), msg(5), msg(6)),
            refetched = listOf(msg(6), msg(5)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 5L, 6L), ids(result))
    }

    // 規則：自己的訊息即使在範圍內且不在歷史裡也保留
    @Test
    fun ownMessage_isKept() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2, 99), msg(3)),
            refetched = listOf(msg(3), msg(1)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 2L, 3L), ids(result))
    }

    // 規則：訪客（selfId null）沒有自己的訊息；userId 也是 null 的訊息不能被當成自己的
    @Test
    fun guest_nullUserIdMessage_isNotOwn() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2, null), msg(3)),
            refetched = listOf(msg(3), msg(1)),
            selfId = null,
        )

        assertEquals(listOf(1L, 3L), ids(result))
    }

    // 規則：歷史是空的沒有範圍可比，畫面上的全部留著
    @Test
    fun emptyHistory_keepsAllDisplayed() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2), msg(3)),
            refetched = emptyList(),
            selfId = 99,
        )

        assertEquals(listOf(1L, 2L, 3L), ids(result))
    }

    // 規則：目前沒有訊息，結果就是重抓的歷史（由小到大）
    @Test
    fun emptyDisplayed_isRefetched() {
        val result = rebuildFromRefetched(
            displayed = emptyList(),
            refetched = listOf(msg(3), msg(1)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 3L), ids(result))
    }

    // 規則：歷史的順序不影響結果（舊的在前也一樣）
    @Test
    fun historyOrderDoesNotMatter() {
        val result = rebuildFromRefetched(
            displayed = listOf(msg(1), msg(2, 42), msg(3)),
            refetched = listOf(msg(1), msg(3)),
            selfId = 99,
        )

        assertEquals(listOf(1L, 3L), ids(result))
    }

    // 規則：同 id 時只留一份、用 remote 的版本，包含自己的訊息
    @Test
    fun sameId_usesRefetchedCopy() {
        val result = rebuildFromRefetched(
            displayed = listOf(Message(2, 99, "u", "old")),
            refetched = listOf(Message(2, 99, "u", "new")),
            selfId = 99,
        )

        assertEquals(listOf(2L), ids(result))
        assertEquals("new", result.single().content)
    }
}
