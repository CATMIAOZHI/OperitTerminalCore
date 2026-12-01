package com.ai.assistance.operit.terminal.provider.type

import com.ai.assistance.operit.terminal.utils.SshCommandOutput
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

class HiddenCommandOutputTest {
    @Test(timeout = 5_000) fun `full stdout is drained while the shell waits for stdin`() = runBlocking {
        val stdout = Channel<String>(1)
        stdout.send("background")
        val canReadStdin = CountDownLatch(1)
        val written = CompletableDeferred<Unit>()
        val shell = launch {
            stdout.send("BEGIN")
            canReadStdin.countDown()
            written.await()
            stdout.send("END")
        }
        val chunks = mutableListOf<String>()
        val end = exchangeHiddenCommand(
            write = {
                check(canReadStdin.await(2, TimeUnit.SECONDS))
                written.complete(Unit)
            },
            read = { readHiddenChunks(stdout, 2_000) { chunks.add(it); it == "END" } },
            abort = { shell.cancel() },
        )
        shell.join()
        assertEquals(HiddenReadEnd.MARKER, end)
        assertEquals(listOf("background", "BEGIN", "END"), chunks)
    }

    @Test(timeout = 5_000) fun `cancellation retires the shell before joining blocked stdin`() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val caller = launch {
            exchangeHiddenCommand<Unit>(
                write = { writing.complete(Unit); check(closed.await(2, TimeUnit.SECONDS)) },
                read = { awaitCancellation() },
                abort = { closed.countDown() },
            )
        }
        writing.await()
        caller.cancelAndJoin()
        assertEquals(0L, closed.count)
    }

    @Test(timeout = 2000) fun `a waiting command reacquires the registered shell under the original timeout`() = runBlocking {
        val stale = Mutex(locked = true)
        val fresh = Mutex(locked = true)
        var registered = stale
        var acquired = 0
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            withRegisteredHiddenShell({ acquired++; registered }, { it }, { it === registered }) { it }
        }
        assertEquals(1, acquired)
        registered = fresh
        stale.unlock()
        fresh.unlock()
        assertSame(fresh, waiting.await())
        assertEquals(2, acquired)

        fresh.lock()
        val expired = withTimeoutOrNull(25) {
            withRegisteredHiddenShell({ registered }, { it }, { it === registered }) { true }
        }
        assertNull(expired)
        fresh.unlock()
    }
    @Test(timeout = 2000) fun `an always-ready channel observes deadline and caller cancellation`() = runBlocking {
        val channel = Channel<String>(1)
        channel.trySend("busy")
        val end = readHiddenChunks(channel, 40) { channel.trySend(it); false }
        assertEquals(HiddenReadEnd.DEADLINE, end)
        var seen = 0
        val caller = launch {
            readHiddenChunks(channel, 1000) {
                seen++
                channel.trySend(it)
                cancel()
                false
            }
        }
        caller.join()
        assertTrue(caller.isCancelled)
        assertEquals(1, seen)
    }
    @Test fun `split control records require complete process and exit numbers`() {
        val output = HiddenCommandOutput("abc")
        output.feed("__OPERIT_HIDDEN_BEGIN__:abc\n__OPERIT_HIDDEN_PID__:abc:12")
        assertNull(output.pid)
        val payload = "文字 😀 __OPERIT_HIDDEN_END__:another:3\nlast"
        ("5\n$payload" + "__OPERIT_HIDDEN_END__:abc:123\n").forEach { output.feed(it.toString()) }
        assertEquals(125, output.pid)
        assertEquals(123, output.result().exitCode)
        assertEquals(payload, output.result().output)
    }

    @Test fun `a long unterminated line returns only its head tail and omitted count`() {
        val output = HiddenCommandOutput("abc")
        output.feed("__OPERIT_HIDDEN_BEGIN__:abc\n__OPERIT_HIDDEN_PID__:abc:999\n")
        val payload = "A".repeat(16_000) + "PRIVATE MIDDLE" + "B".repeat(48_000)
        payload.chunked(13).forEach(output::feed)
        output.feed("__OPERIT_HIDDEN_END__:abc:0\n")
        assertEquals(0, output.result().exitCode)
        assertEquals("A".repeat(16_000) + "\n[… 14 characters omitted …]\n" + "B".repeat(48_000), output.result().output)
    }

    @Test fun `SSH keeps UTF-8 across byte boundaries and orders large stderr after stdout`() {
        val stdout = SshCommandOutput()
        val stderr = SshCommandOutput()
        val start = "界😀".repeat(6_000)
        val errors = "e".repeat(60_000)
        start.toByteArray().forEach { stdout.write(it.toInt()) }
        stderr.write(errors.toByteArray())
        val result = stdout.withStderr(stderr)
        assertTrue(result.startsWith(start.take(16_000)))
        assertTrue(result.endsWith(errors.takeLast(48_000)))
        assertTrue(result.contains("14001 characters omitted"))
    }
}
