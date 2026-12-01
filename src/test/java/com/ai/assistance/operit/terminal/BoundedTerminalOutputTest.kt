package com.ai.assistance.operit.terminal

import org.junit.Assert.*
import org.junit.Test

class BoundedTerminalOutputTest {
    @Test fun `one byte writes and large blocks keep the same ends and omission count`() {
        val output = BoundedTerminalOutput(137)
        val expected = StringBuilder()
        for (text in List(370) { (it % 10).toString() } + listOf("x".repeat(1000), "last")) {
            output.append(text)
            expected.append(text)
            for (budget in listOf(8, 60, 137)) {
                val head = budget / 4
                val preview = if (expected.length <= budget) expected.toString() else
                    "${expected.take(head)}\n[… ${expected.length - budget} characters omitted …]\n${expected.takeLast(budget - head)}"
                assertEquals(preview, output.preview(budget))
            }
        }
        output.clear()
        output.append("new")
        assertEquals("new", output.preview())
        assertEquals(3L, output.total)
    }

    @Test fun `joining two shortened streams retains the original combined character count`() {
        val first = BoundedTerminalOutput(12)
        val second = BoundedTerminalOutput(12)
        first.append("abcdefghijklmnopqrstuvwxyz")
        second.append("0123456789abcdef")
        first.append(second)
        assertEquals("abc\n[… 30 characters omitted …]\n789abcdef", first.preview())
    }

    @Test fun `foreground collection uses bounded fallback and a nonempty completion replaces it`() {
        val output = BoundedTerminalOutput(12)
        repeat(10_000) { output.append(CommandExecutionEvent("c", "s", "ab", false)) }
        output.append(CommandExecutionEvent("c", "s", "", true))
        assertEquals(12, output.length)
        assertEquals("aba\n[… 19988 characters omitted …]\nbabababab", output.preview())

        val notice = "\n[… 100 characters omitted …]\n"
        output.append(CommandExecutionEvent("c", "s", "x${notice}end", true, outputCut = true,
            originalOutputChars = 104, noticeStart = 1, noticeLength = notice.length))
        assertEquals("x${notice}end", output.preview())
        assertEquals(104L, output.total)
    }
}
