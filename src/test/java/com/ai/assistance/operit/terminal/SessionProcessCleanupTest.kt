package com.ai.assistance.operit.terminal

import org.junit.Assert.*
import org.junit.Test

class SessionProcessCleanupTest {
    @get:org.junit.Rule val folder = org.junit.rules.TemporaryFolder()

    @Test fun `long and short stat records on the same reader keep their own boundaries`() {
        val file = folder.newFile("stat")
        for (comm in listOf("long (child)".repeat(300), "s")) {
            file.writeText("44 ($comm) S 1 44 44 " + "0 ".repeat(15) + "1234\n")
            assertEquals(SessionProcessIdentity(44, 44, 1234, "S"), readSessionStat(file))
        }
    }
    @Test
    fun `stat with parentheses and spaces in comm keeps the correct session and start time`() {
        // pid, comm, state, ppid, pgrp, session, tty ... starttime
        val stat = "22175 (less (pager)) S 22174 22174 20512 " +
            List(15) { "0" }.joinToString(" ") + " 87654321 0"
        assertEquals(SessionProcessIdentity(22175, 20512, 87654321, "S"), parseSessionProcessStat(stat))
    }

    @Test
    fun `incomplete or malformed proc entries are not process identities`() {
        assertNull(parseSessionProcessStat(""))
        assertNull(parseSessionProcessStat("42 (gone) Z 1"))
        assertNull(parseSessionProcessStat("not a proc stat"))
    }
}
