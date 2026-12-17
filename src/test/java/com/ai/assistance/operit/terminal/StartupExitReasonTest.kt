package com.ai.assistance.operit.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/** A shell that stops before it is ready reports only known messages, never the rest of its output. */
class StartupExitReasonTest {
    private val missing = "这个版本缺少终端的代理组件，终端没有启动（不会改成直连）。"

    @Test
    fun knownMessagesGoOutAndEverythingElseStays() {
        val output = "\u001b[1A\u001b[K\u001b[1A\u001b[KPRoot startup probe failed.\r\n" +
            "exit_code=1\r\nubuntu_path=/data/user/0/x/ubuntu\r\n" +
            "+ sshpass -p hunter2 ssh root@example.com\r\n" +
            "--- proot stdout/stderr begin ---\r\n$missing\r\n--- proot stdout/stderr end ---\r\n"
        assertEquals(
            "Terminal exited before it was ready (exit code 1): PRoot startup probe failed. $missing",
            TerminalManager.startupExitReason(1, output, setOf(missing)),
        )
    }

    @Test
    fun withoutKnownMessagesOnlyTheExitIsTold() {
        assertEquals(
            "Terminal exited before it was ready",
            TerminalManager.startupExitReason(null, "+ sshpass -p hunter2 ssh root@example.com\n", emptySet()),
        )
    }
}
