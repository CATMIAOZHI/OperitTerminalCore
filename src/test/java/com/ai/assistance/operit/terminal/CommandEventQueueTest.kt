package com.ai.assistance.operit.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Events waiting for a stalled subscriber stay bounded without losing a start or a completion. */
class CommandEventQueueTest {
    private fun drain(queue: CommandEventQueue) = generateSequence { queue.poll() }.toList()

    @Test fun `queue and producer gaps are counted once in a live model preview`() {
        val queue = CommandEventQueue(maxEvents = 1)
        val output = BoundedTerminalOutput()
        queue.offer(CommandExecutionEvent("c", "s", "head", false))
        output.append(requireNotNull(queue.poll()))
        queue.offer(CommandExecutionEvent("c", "s", "dropped", false))
        val notice = "\n[… 100 characters omitted …]\n"
        queue.offer(CommandExecutionEvent("c", "s", "a${notice}end", false, outputCut = true,
            originalOutputChars = 104, noticeStart = 1, noticeLength = notice.length))
        drain(queue).forEach { output.append(it) }
        assertEquals(115L, output.total)
        assertEquals("head\n[… 108 characters omitted …]\nend", output.preview())
    }

    @Test
    fun `stalled delivery keeps start, newest screen and completion, and says what it skipped`() {
        val queue = CommandEventQueue(maxChars = 100_000, maxEvents = 100)
        assertTrue(queue.offer(CommandExecutionEvent("c", "s", "", false)))
        val chunk = "x".repeat(1_000)
        repeat(300) {
            assertFalse(queue.offer(CommandExecutionEvent("c", "s", chunk, false)))
            queue.offer(CommandExecutionEvent("c", "s", "", false, screen = "screen $it"))
            queue.offer(CommandExecutionEvent("c", "s", "", false))
        }
        queue.offer(CommandExecutionEvent("c", "s", "x", false))
        queue.offer(CommandExecutionEvent("c", "s", "done", true))

        val delivered = drain(queue)
        assertEquals(CommandExecutionEvent("c", "s", "", false), delivered.first())
        assertEquals("done", delivered.last().outputChunk)
        assertTrue(delivered.last().isCompleted)
        assertEquals(listOf("screen 299"), delivered.mapNotNull { it.screen })
        assertTrue(delivered.size <= 101)
        assertTrue(delivered.any { it.outputChunk.startsWith("[… ") && "skipped" in it.outputChunk })
        assertTrue(delivered.none { !it.isCompleted && it.outputChunk.isEmpty() && it.screen == null && it !== delivered.first() })
        assertNull(queue.poll())
    }

    @Test
    fun `starts and completions always arrive, leaving out their content and saying so once over the limit`() {
        val queue = CommandEventQueue(maxChars = 50_000, maxEvents = 100)
        repeat(20) {
            queue.offer(CommandExecutionEvent("c$it", "s", "", false))
            queue.offer(CommandExecutionEvent("c$it", "s", "y".repeat(40_000) + "end$it", true, screen = "p".repeat(12_000)))
        }
        repeat(200) { queue.offer(CommandExecutionEvent("d", "s", "z".repeat(1_000), false)) }

        val delivered = drain(queue)
        assertTrue(delivered.sumOf { it.outputChunk.length + (it.screen?.length ?: 0) } <= 50_000 + 20 * 200)
        val completions = delivered.filter { it.isCompleted }
        assertEquals(20, completions.size)
        completions.forEachIndexed { i, event ->
            if (event.outputCut) {
                assertTrue(event.outputChunk.startsWith("[… ") && "could not be kept" in event.outputChunk)
                assertTrue(event.screenCut && event.screen == null)
            } else {
                assertEquals("y".repeat(40_000) + "end$i", event.outputChunk)
            }
        }
        assertTrue(completions.any { it.outputCut })
        assertEquals(20, delivered.count { !it.isCompleted && it.commandId.startsWith("c") })
        assertTrue(delivered.count { it.commandId == "d" } <= 60)
    }

    @Test
    fun `skipped output is told per session`() {
        val queue = CommandEventQueue(maxChars = 5_000, maxEvents = 100)
        queue.offer(CommandExecutionEvent("c", "a", "", false))
        queue.offer(CommandExecutionEvent("c", "b", "", false))
        repeat(10) { queue.offer(CommandExecutionEvent("c", "a", "z".repeat(1_000), false)) }
        queue.offer(CommandExecutionEvent("c", "b", "fine", false))

        val forB = drain(queue).filter { it.sessionId == "b" }
        assertEquals(listOf("", "fine"), forB.map { it.outputChunk })
    }
}
