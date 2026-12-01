package com.ai.assistance.operit.terminal.provider.type

import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class HiddenReadEnd { MARKER, EOF, DEADLINE }

/** Drain stdout while writing stdin. On cancellation, retire the shell before joining a blocked write. */
internal suspend fun <T> exchangeHiddenCommand(
    write: () -> Unit, read: suspend () -> T, abort: suspend (Exception) -> Unit,
): T = coroutineScope {
    val writer = launch(Dispatchers.IO) { write() }
    try {
        val result = read()
        writer.join()
        result
    } catch (error: Exception) {
        withContext(NonCancellable) { abort(error) }
        throw error
    }
}

/** The receiving channel can stay ready indefinitely, without suspending to observe cancellation. */
internal suspend fun readHiddenChunks(
    channel: ReceiveChannel<String>, timeoutMs: Long, consume: (String) -> Boolean,
): HiddenReadEnd {
    val started = System.nanoTime()
    return withTimeoutOrNull(timeoutMs) {
        var end = HiddenReadEnd.DEADLINE
        while ((System.nanoTime() - started) / 1_000_000 < timeoutMs) {
            currentCoroutineContext().ensureActive()
            val chunk = channel.receiveCatching().getOrNull()
            if (chunk == null || consume(chunk)) {
                end = if (chunk == null) HiddenReadEnd.EOF else HiddenReadEnd.MARKER
                break
            }
        }
        end
    } ?: HiddenReadEnd.DEADLINE
}

/** Recognizes shell control records even when a read divides the token or its numeric value. */
internal class HiddenCommandOutput(token: String) {
    private val begin = "__OPERIT_HIDDEN_BEGIN__:$token"
    private val pidMark = "__OPERIT_HIDDEN_PID__:$token:"
    private val end = "__OPERIT_HIDDEN_END__:$token:"
    private val text = BoundedTerminalOutput()
    private var pending = ""
    private var numberFor: String? = null
    private var started = false
    var done = false
        private set
    var pid: Int? = null
        private set
    private var exitCode: Int? = null

    fun feed(chunk: String) {
        var data = pending + chunk
        pending = ""
        while (data.isNotEmpty() && !done) {
            val marker = numberFor
            if (marker != null) {
                val nl = data.indexOf('\n')
                if (nl < 0 && data.length <= 32) {
                    pending = data
                    return
                }
                val number = data.take(if (nl < 0) 32 else minOf(nl, 32)).trim().toIntOrNull()
                when (marker) {
                    pidMark -> pid = number?.takeIf { it > 1 }
                    end -> {
                        exitCode = number
                        done = true
                    }
                }
                numberFor = null
                data = if (nl < 0) "" else data.substring(nl + 1)
                continue
            }
            val markers = if (!started) listOf(begin) else if (pid == null) listOf(pidMark, end) else listOf(end)
            val next = markers.map { it to data.indexOf(it) }.filter { it.second >= 0 }.minByOrNull { it.second }
            if (next != null) {
                if (started) text.append(data, 0, next.second)
                numberFor = next.first
                started = true
                data = data.substring(next.second + next.first.length)
            } else {
                // All markers start with '_'. Keep only the actual partial match, not a fixed block.
                var keep = minOf(data.length, markers.maxOf { it.length } - 1)
                while (keep > 0 && markers.none { it.regionMatches(0, data, data.length - keep, keep) }) keep--
                if (started) text.append(data, 0, data.length - keep)
                pending = data.takeLast(keep)
                return
            }
        }
    }

    fun result(state: HiddenExecResult.State? = null, error: String = ""): HiddenExecResult {
        if (started && !done && numberFor == null) {
            text.append(pending)
            pending = ""
        }
        val output = text.preview().trim('\r', '\n')
        val status = state ?: when {
            !started -> HiddenExecResult.State.MISSING_BEGIN_MARKER
            !done -> HiddenExecResult.State.MISSING_END_MARKER
            exitCode == null -> HiddenExecResult.State.INVALID_EXIT_CODE
            else -> HiddenExecResult.State.OK
        }
        return HiddenExecResult(output, exitCode ?: -1, status,
            error.ifEmpty { if (status == HiddenExecResult.State.OK) "" else "Hidden exec: $status" })
    }

}
