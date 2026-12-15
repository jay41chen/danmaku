package io.github.jay41chen.danmaku.ui.room

import io.github.jay41chen.danmaku.domain.model.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuLauncherTest {
    private val now = 100_000L
    private val laneTime = 5_000L

    private fun queued(id: Long, userId: Long? = 7, enqueuedAt: Long = now) =
        QueuedDanmaku(Message(id, userId, "u", "m$id"), enqueuedAt)

    private fun DanmakuLauncher.run(
        queue: List<QueuedDanmaku>,
        hidden: Set<Long> = emptySet(),
        selfId: Long? = null,
        isFlying: (Long) -> Boolean = { false },
        launched: MutableList<Long> = mutableListOf(),
    ): List<DanmakuLaunch> = launch(
        queue = queue,
        hiddenUserIds = hidden,
        selfId = selfId,
        stageWidthPx = 1000f,
        nowEpochMillis = now,
        laneTimeMillis = laneTime,
        gapPx = 16f,
        selfExtraPx = 12f,
        isFlying = isFlying,
        textWidthPx = { 100f },
        onLaunched = { launched += it },
    )

    @Test
    fun freshItem_launchesOnLane0() {
        val notified = mutableListOf<Long>()
        val result = DanmakuLauncher(3).run(listOf(queued(1)), launched = notified)
        assertEquals(1, result.size)
        assertEquals(0, result[0].lane)
        assertEquals(laneTime, result[0].startMillis)
        assertEquals(100f, result[0].widthPx, 0.01f)
        assertEquals(listOf(1L), notified)
    }

    @Test
    fun staleItem_notLaunched_butNotified() {
        val notified = mutableListOf<Long>()
        val result = DanmakuLauncher(3).run(listOf(queued(1, enqueuedAt = now - 3001)), launched = notified)
        assertTrue(result.isEmpty())
        assertEquals(listOf(1L), notified)
    }

    @Test
    fun hiddenUser_notLaunched_butNotified() {
        val notified = mutableListOf<Long>()
        val result = DanmakuLauncher(3).run(listOf(queued(1, userId = 7)), hidden = setOf(7L), launched = notified)
        assertTrue(result.isEmpty())
        assertEquals(listOf(1L), notified)
    }

    @Test
    fun alreadyFlying_notLaunched() {
        val result = DanmakuLauncher(3).run(listOf(queued(1)), isFlying = { true })
        assertTrue(result.isEmpty())
    }

    @Test
    fun sameQueueTwice_launchesOnce() {
        val launcher = DanmakuLauncher(3)
        val queue = listOf(queued(1))
        assertEquals(1, launcher.run(queue).size)
        assertTrue(launcher.run(queue).isEmpty())
    }

    @Test
    fun lanesFull_notSelf_dropped_butNotified() {
        val notified = mutableListOf<Long>()
        val result = DanmakuLauncher(1).run(listOf(queued(1), queued(2)), launched = notified)
        assertEquals(1, result.size)
        assertEquals(1L, result[0].message.id)
        assertEquals(listOf(1L, 2L), notified)
    }

    @Test
    fun lanesFull_dropped_returnsEmpty() {
        val launcher = DanmakuLauncher(1)
        launcher.run(listOf(queued(1)))
        val notified = mutableListOf<Long>()
        val result = launcher.run(listOf(queued(2)), launched = notified)
        assertTrue(result.isEmpty())
        assertEquals(listOf(2L), notified)
    }

    @Test
    fun selfItem_addsSelfExtraToWidth() {
        val result = DanmakuLauncher(3).run(listOf(queued(1, userId = 7)), selfId = 7)
        assertTrue(result[0].isSelf)
        assertEquals(112f, result[0].widthPx, 0.01f)
    }
}
