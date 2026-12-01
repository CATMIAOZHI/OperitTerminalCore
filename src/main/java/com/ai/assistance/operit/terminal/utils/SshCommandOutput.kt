package com.ai.assistance.operit.terminal.utils

import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** JSch delivers arbitrary byte chunks. Keep incomplete UTF-8 sequences until the next write. */
internal class SshCommandOutput : OutputStream() {
    private val bytes = ByteBuffer.allocate(4096)
    private val chars = CharBuffer.allocate(4096)
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val text = BoundedTerminalOutput()
    private var finished = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()))

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (finished) return
        var pos = off
        while (pos < off + len) {
            val count = minOf(bytes.remaining(), off + len - pos)
            bytes.put(b, pos, count)
            pos += count
            decode(false)
        }
    }

    private fun decode(end: Boolean) {
        bytes.flip()
        do {
            chars.clear()
            val result = decoder.decode(bytes, chars, end)
            chars.flip()
            text.append(chars)
        } while (result.isOverflow)
        bytes.compact()
    }

    @Synchronized
    private fun finish(): BoundedTerminalOutput {
        if (!finished) {
            decode(true)
            finished = true
        }
        return text
    }

    fun withStderr(stderr: SshCommandOutput): String {
        val out = finish()
        val err = stderr.finish()
        if (out.omitted == 0L && err.omitted == 0L && out.total + err.total < 64_000) {
            return listOf(out.preview(), err.preview()).map { it.trimEnd() }.filter { it.isNotBlank() }.joinToString("\n")
        }
        if (out.length > 0 && err.length > 0) out.append("\n")
        out.append(err)
        return out.preview().trimEnd()
    }
}
