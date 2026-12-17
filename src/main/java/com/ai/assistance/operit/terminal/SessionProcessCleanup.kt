package com.ai.assistance.operit.terminal

import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

internal data class SessionProcessIdentity(
    val pid: Int,
    val sessionId: Int,
    val startTime: Long,
    val state: String,
)

/** comm may contain spaces and parentheses; fields after its final ')' have fixed offsets. */
internal fun parseSessionProcessStat(text: String): SessionProcessIdentity? {
    var cursor = text.lastIndexOf(')')
    if (cursor <= 0) return null
    val pid = text.substringBefore(' ').toIntOrNull() ?: return null
    cursor++
    var state = ""
    var sid = 0
    for (field in 0..19) {
        while (cursor < text.length && text[cursor].isWhitespace()) cursor++
        val start = cursor
        while (cursor < text.length && !text[cursor].isWhitespace()) cursor++
        if (cursor == start) return null
        when (field) {
            0 -> state = text.substring(start, cursor)
            3 -> sid = text.substring(start, cursor).toIntOrNull() ?: return null
            19 -> return SessionProcessIdentity(pid, sid, text.substring(start, cursor).toLongOrNull() ?: return null, state)
        }
    }
    return null
}

private class ProcReader {
    private val scratch = ByteArray(1024)

    fun text(file: File): String = file.inputStream().use { input ->
        var used = 0
        while (used < scratch.size) {
            val count = input.read(scratch, used, scratch.size - used)
            if (count < 0) return@use String(scratch, 0, used, Charsets.UTF_8)
            used += count
        }
        val rest = java.io.ByteArrayOutputStream()
        rest.write(scratch)
        while (true) {
            val count = input.read(scratch)
            if (count < 0) break
            rest.write(scratch, 0, count)
        }
        rest.toString("UTF-8")
    }
}

private val procReader = ThreadLocal.withInitial { ProcReader() }

internal fun readSessionProcess(pid: Int): SessionProcessIdentity? = readSessionStat(File("/proc/$pid/stat"))

internal fun readSessionStat(file: File): SessionProcessIdentity? = runCatching {
    parseSessionProcessStat(checkNotNull(procReader.get()).text(file))
}.getOrNull()

private fun processExecutable(pid: Int): String? = runCatching {
    checkNotNull(procReader.get()).text(File("/proc/$pid/cmdline")).substringBefore('\u0000').substringAfterLast('/')
}.getOrNull()

private val prootExecutables = setOf("proot", "proot-net", "proot.bin", "libproot.so")

private fun tracerOf(pid: Int): Int? = runCatching {
    checkNotNull(procReader.get()).text(File("/proc/$pid/status")).lineSequence()
        .firstOrNull { it.startsWith("TracerPid:") }?.substringAfter(':')?.trim()?.toIntOrNull()
}.getOrNull()

/**
 * The live processes in [owner]'s PTY session as (pid, start time), the owner included, plus those
 * its PRoot still traces after they left the session (a daemon that called setsid), since closing
 * the session has PRoot end them too. Null when they cannot all be seen: the owner is gone or its
 * pid was reused, or the session runs `su` (a root shell started through su lives outside this
 * session). Only looks, never signals.
 */
internal fun ptySessionMembers(owner: SessionProcessIdentity): Set<Pair<Int, Long>>? {
    val current = readSessionProcess(owner.pid) ?: return null
    if (current.startTime != owner.startTime || current.state == "Z" || current.state == "X") return null
    val entries = File("/proc").listFiles() ?: return null
    val members = HashSet<Pair<Int, Long>>()
    val outside = ArrayList<SessionProcessIdentity>()
    val tracers = HashSet<Int>()
    for (entry in entries) {
        val member = entry.name.toIntOrNull()?.let(::readSessionProcess) ?: continue
        if (member.state == "Z" || member.state == "X") continue
        if (member.sessionId != owner.sessionId) {
            outside += member
            continue
        }
        when (processExecutable(member.pid)) {
            "su" -> return null
            in prootExecutables -> tracers += member.pid
        }
        members += member.pid to member.startTime
    }
    if (tracers.isNotEmpty()) outside.forEach { if (tracerOf(it.pid) in tracers) members += it.pid to it.startTime }
    return members
}

/**
 * Only for retiring a PTY, never for continuing to use its shell.
 * forkpty creates a new session. Signal PRoot first so its tracer can kill/reap tracees;
 * then kill remaining members of that same session, checking identities before each signal.
 */
internal suspend fun terminatePtySession(owner: SessionProcessIdentity, timeoutMs: Long): Boolean {
    if (owner.pid <= 1 || owner.sessionId != owner.pid) return false
    val knownMembers = mutableMapOf(owner.pid to owner)
    fun missing(pid: Int): Boolean = try {
        Os.kill(pid, 0)
        false
    } catch (error: ErrnoException) {
        error.errno == OsConstants.ESRCH
    }
    fun exited(member: SessionProcessIdentity): Boolean {
        val current = readSessionProcess(member.pid) ?: return missing(member.pid)
        return current.startTime != member.startTime || current.state in setOf("Z", "X")
    }
    fun members(): List<SessionProcessIdentity>? {
        val currentOwner = readSessionProcess(owner.pid)
        if (currentOwner == null && !missing(owner.pid)) return null
        if (currentOwner != null &&
            (currentOwner.startTime != owner.startTime || currentOwner.sessionId != owner.sessionId)) return null
        return File("/proc").listFiles()?.mapNotNull { entry ->
            entry.name.toIntOrNull()?.let(::readSessionProcess)
        }?.filter { it.sessionId == owner.sessionId && it.state != "Z" && it.state != "X" }
            ?.also { list -> list.forEach { knownMembers[it.pid] = it } }
    }
    fun allExited(): Boolean = members()?.isEmpty() == true && knownMembers.values.all(::exited)
    fun signal(member: SessionProcessIdentity, value: Int) {
        val current = readSessionProcess(member.pid) ?: return
        if (current.startTime == member.startTime && current.sessionId == owner.sessionId) {
            runCatching { Os.kill(member.pid, value) }
        }
    }
    val initial = members() ?: return false
    initial.filter { processExecutable(it.pid) in prootExecutables }
        .forEach { signal(it, OsConstants.SIGQUIT) }

    val graceful = withTimeoutOrNull((timeoutMs / 2).coerceAtLeast(1)) {
        while (!allExited()) delay(25)
        true
    }
    if (graceful == true) return true
    return withTimeoutOrNull((timeoutMs / 2).coerceAtLeast(1)) {
        while (true) {
            val remaining = members() ?: return@withTimeoutOrNull false
            if (remaining.isEmpty() && knownMembers.values.all(::exited)) return@withTimeoutOrNull true
            // Kill descendants before the leader, keeping PRoot alive as long as possible.
            remaining.sortedBy { it.pid == owner.pid }.forEach { signal(it, OsConstants.SIGKILL) }
            delay(25)
        }
        @Suppress("UNREACHABLE_CODE")
        false
    } ?: false
}
