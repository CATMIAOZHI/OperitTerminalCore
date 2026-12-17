package com.ai.assistance.operit.terminal

import android.content.Context
import android.util.Log
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.launch
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import com.ai.assistance.operit.terminal.data.TerminalState
import com.ai.assistance.operit.terminal.data.CommandHistoryItem
import com.ai.assistance.operit.terminal.data.QueuedCommand
import com.ai.assistance.operit.terminal.view.domain.OutputProcessor
import java.util.UUID
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import com.ai.assistance.operit.terminal.data.PackageManagerType
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.utils.SourceManager
import com.ai.assistance.operit.terminal.utils.SSHConfigManager
import com.ai.assistance.operit.terminal.utils.SSHDServerManager
import com.ai.assistance.operit.terminal.provider.filesystem.FileSystemProvider
import com.ai.assistance.operit.terminal.provider.filesystem.LocalFileSystemProvider
import com.ai.assistance.operit.terminal.provider.filesystem.PRootBindMount
import com.ai.assistance.operit.terminal.provider.filesystem.PRootMountMapping
import com.ai.assistance.operit.terminal.provider.type.HiddenExecResult
import com.ai.assistance.operit.terminal.provider.type.TerminalProvider
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import com.ai.assistance.operit.terminal.provider.type.LocalTerminalProvider
import com.ai.assistance.operit.terminal.provider.type.SSHTerminalProvider
import com.ai.assistance.operit.terminal.data.TerminalSessionData
import com.ai.assistance.operit.terminal.view.domain.ansi.AnsiTerminalEmulator
import com.ai.assistance.operit.terminal.view.domain.ansi.AnsiUtils

class TerminalSessionCleanupPendingException(
    val sessionId: String,
    message: String,
) : Exception(message)

class TerminalSessionCleanupPendingCancellationException(
    val sessionId: String,
    cause: CancellationException,
) : CancellationException(cause.message) {
    init {
        initCause(cause)
    }
}

enum class TerminalSessionCloseOutcome {
    CLOSED,
    ALREADY_CLOSED,
    TERMINATION_TIMEOUT,
}

class TerminalManager private constructor(
    private val context: Context
) {
    internal val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    /**
     * Each session's output reader blocks a thread for the session's whole life. Kept off the 64
     * threads Dispatchers.IO shares with the rest of the app, so many open sessions cannot leave
     * settings reads and network calls waiting for a thread.
     */
    private val ptyReadDispatcher = Dispatchers.IO.limitedParallelism(PTY_READ_THREADS)
    private val envInitMutex = Mutex()
    private var isEnvInitialized = false

    private val filesDir: File = context.filesDir
    private val usrDir: File = File(filesDir, "usr")
    private val binDir: File = File(usrDir, "bin")
    private val nativeLibDir: String = context.applicationInfo.nativeLibraryDir
    private val activeSessions = ConcurrentHashMap<String, TerminalSession>()
    private val closingSessions = ConcurrentHashMap.newKeySet<String>()
    private val sessionProcesses = ConcurrentHashMap<String, Process>()
    private val sessionStartups = ConcurrentHashMap<String, CompletableDeferred<Process?>>()
    /** Sessions [createNewSession] is still waiting for; each goes, with its output, once the wait ends. */
    private val startupWaits = ConcurrentHashMap<String, StartupWait>()
    private val processReapJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val localPtys = ConcurrentHashMap<String, Pty>()
    private val groupCloseJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    /** Optional host logger. Lifecycle diagnostics contain IDs, never commands or output. */
    @Volatile var lifecycleLogger: ((String, Throwable?) -> Unit)? = null

    private fun logLifecycle(message: String, error: Throwable? = null) {
        Log.i(TAG, message, error)
        runCatching { lifecycleLogger?.invoke(message, error) }
    }
    
    // SharedPreferences for reading settings
    private val prefs = context.getSharedPreferences("terminal_settings", Context.MODE_PRIVATE)
    /** The chroot mode the start script was last written with; null before it is written. */
    @Volatile private var scriptChroot: Boolean? = null

    // 核心组件
    private val sessionManager = SessionManager(this)
    private val outputProcessor = OutputProcessor(
        omissionNotice = { count -> context.getString(R.string.terminal_omitted_characters, count) },
        onCommandExecutionEvent = { event -> queueCommandEvent(event) },
        onDirectoryChangeEvent = { event ->
            coroutineScope.launch {
                _directoryChangeEvents.emit(event)
            }
        },
        onCommandCompleted = { sessionId ->
            coroutineScope.launch {
                processNextQueuedCommand(sessionId)
            }
        }
    )
    private val sourceManager = SourceManager(context)
    private val sshConfigManager = SSHConfigManager(context)
    private val sshdServerManager = SSHDServerManager.getInstance(context)
    
    // 单例的 TerminalProvider
    private var terminalProvider: TerminalProvider? = null
    private var localTerminalProvider: TerminalProvider? = null
    private val sessionProviders = ConcurrentHashMap<String, TerminalProvider>()
    private val providerMutex = Mutex()

    // 状态和事件流
    private val _commandExecutionEvents = MutableSharedFlow<CommandExecutionEvent>()
    val commandExecutionEvents: SharedFlow<CommandExecutionEvent> = _commandExecutionEvents.asSharedFlow()

    private val _directoryChangeEvents = MutableSharedFlow<SessionDirectoryEvent>()
    val directoryChangeEvents: SharedFlow<SessionDirectoryEvent> = _directoryChangeEvents.asSharedFlow()

    // 暴露会话管理器的状态
    val terminalState: StateFlow<TerminalState> = sessionManager.state

    /** Command events not yet delivered; one coroutine at a time delivers them, in order. */
    private val commandEventQueue = CommandEventQueue()

    /**
     * Delivers [event] after the ones before it. It used to start a coroutine per event: with a slow
     * subscriber those piled up, each holding its event (a screen picture is up to 12,000
     * characters), and they could arrive out of order. [CommandEventQueue] keeps the waiting ones
     * small.
     */
    private fun queueCommandEvent(event: CommandExecutionEvent) {
        if (commandEventQueue.offer(event)) coroutineScope.launch { deliverCommandEvents() }
    }

    private suspend fun deliverCommandEvents() {
        var drained = false
        try {
            while (true) _commandExecutionEvents.emit(commandEventQueue.poll() ?: break)
            drained = true
        } finally {
            // Stopped early (the scope was cancelled): a later event starts delivery again.
            if (!drained) commandEventQueue.stopped()
        }
    }

    /**
     * For memory samples: the open sessions, and the output text they still hold (the current
     * command's pages and buffers). Each session is read as it is now, under the lock its output is
     * written with, one lock at a time.
     */
    fun outputStats(): Pair<Int, Long> {
        var open = 0
        var chars = 0L
        val listedSessions = terminalState.value.sessions
        listedSessions.forEach { listed ->
            // A session's copies share one lifecycle: looked up again under its lock, it is the current one.
            synchronized(listed.commandLifecycle) {
                val session = if (terminalState.value.sessions === listedSessions) listed
                    else sessionManager.getSession(listed.id) ?: return@synchronized
                if (session.commandLifecycle.closed) return@synchronized
                open++
                val item = session.currentExecutingCommand
                chars += (item?.completedOutput?.length?.toLong() ?: 0L) + (item?.output?.length ?: 0) +
                    session.currentCommandOutput.length + session.rawBuffer.length
            }
        }
        return open to chars
    }

    // 为了向后兼容，提供单独的状态流
    val sessions = terminalState.map { it.sessions }
    val currentSessionId = terminalState.map { it.currentSessionId }
    val currentDirectory = terminalState.map { it.currentSession?.currentDirectory ?: "$ " }
    val isInteractiveMode = terminalState.map { it.currentSession?.isInteractiveMode ?: false }
    val interactivePrompt = terminalState.map { it.currentSession?.interactivePrompt ?: "" }
    val isFullscreen = terminalState.map { it.currentSession?.isFullscreen ?: false }
    val terminalEmulator = terminalState.map { it.currentSession?.ansiParser ?: AnsiTerminalEmulator() }

    companion object {
        /** Output readers that may block at once; well above any number of sessions kept open. */
        private const val PTY_READ_THREADS = 1024
        @Volatile private var ubuntuArchivePreparer: (suspend (Context, File) -> Unit)? = null
        @Volatile private var extraEnvironmentProvider: (() -> Map<String, String>)? = null

        /**
         * Variables the host gives every shell started from now on (e.g. a proxy address); the
         * values must not contain spaces. A provider that throws keeps the shell from starting.
         */
        fun setExtraEnvironmentProvider(provider: (() -> Map<String, String>)?) {
            extraEnvironmentProvider = provider
        }

        @Volatile private var sshProxyProvider: ((String) -> Pair<String, Int>?)? = null

        /**
         * The HTTP proxy (host, port) the app's own SSH connection to a host must go through, or
         * null for a direct connection. A provider that throws keeps the connection from being made.
         */
        fun setSshProxyProvider(provider: ((String) -> Pair<String, Int>?)?) {
            sshProxyProvider = provider
        }

        internal fun sshProxy(host: String): Pair<String, Int>? = sshProxyProvider?.invoke(host)

        /**
         * Where the host keeps the terminal's network guard: while it gives one, every Ubuntu
         * shell starts in the PRoot that sends all its network traffic through the proxy the
         * [NetworkGuard.statusFile] describes; a shell that cannot (chroot, guard missing) does
         * not start. A provider that throws keeps the shell from starting.
         */
        data class NetworkGuard(
            val statusFile: String,
            /** Shown when the shell cannot start in it (chroot). */
            val refusedMessage: String,
            /** Shown when the guard is not in this build. */
            val missingMessage: String,
        )

        @Volatile private var networkGuardProvider: (() -> NetworkGuard?)? = null

        fun setNetworkGuardProvider(provider: (() -> NetworkGuard?)?) {
            networkGuardProvider = provider
        }

        /** The variables that start a shell in the guard (none when there is none). */
        internal fun networkGuardEnvironment(): Map<String, String> {
            val guard = networkGuardProvider?.invoke() ?: return emptyMap()
            guardMessages = setOf(guard.refusedMessage.trim(), guard.missingMessage.trim())
            return mapOf(
                "OPERIT_NET_GUARD" to guard.statusFile,
                "OPERIT_NET_GUARD_REFUSED" to guard.refusedMessage,
                "OPERIT_NET_GUARD_MISSING" to guard.missingMessage,
            )
        }

        internal fun extraEnvironment(): Map<String, String> =
            extraEnvironmentProvider?.invoke().orEmpty().onEach { (key, value) ->
                require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && value.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it == '$' || it == '`' }) {
                    "Invalid terminal environment variable $key"
                }
            }

        /** Host may supply a verified archive; standalone consumers retain bundled assets. */
        fun setUbuntuArchivePreparer(preparer: suspend (Context, File) -> Unit) {
            ubuntuArchivePreparer = preparer
        }
        @Volatile
        private var INSTANCE: TerminalManager? = null

        fun getInstance(context: Context): TerminalManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: TerminalManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        /** The terminal when something already started it; never starts one (for memory samples). */
        fun peek(): TerminalManager? = INSTANCE

        private const val TAG = "TerminalManager"
        private const val UBUNTU_FILENAME = "ubuntu-noble-aarch64-pd-v4.18.0.tar.xz"
        private const val MAX_HISTORY_ITEMS = 500
        private const val MAX_OUTPUT_LINES_PER_ITEM = 1000
        private const val TERMINAL_ENTER = "\r"
        private const val SESSION_INITIALIZATION_TIMEOUT_MS = 30_000L
        private const val SESSION_CLOSE_TIMEOUT_MS = 3_000L
        /** What the start script prints when the network guard keeps a shell from starting. */
        @Volatile private var guardMessages: Set<String> = emptySet()

        /** Characters of startup output kept, which [startupExitReason] looks through. */
        private const val STARTUP_OUTPUT_KEPT = 4_000
        private const val PROBE_FAILED_LINE = "PRoot startup probe failed."

        /**
         * Why a shell stopped before it was ready: its exit code when known, then only the lines
         * of [output] that are known messages (the network guard's, PRoot's failed probe). Nothing
         * else the shell printed goes out: it can hold commands, passwords (sshpass) or paths, and
         * the reason ends up in logs.
         */
        internal fun startupExitReason(exitCode: Int?, output: String, known: Set<String> = guardMessages): String {
            val head = "Terminal exited before it was ready" + (exitCode?.let { " (exit code $it)" } ?: "")
            val allowed = known.filter { it.isNotEmpty() }.toSet() + PROBE_FAILED_LINE
            val lines = AnsiUtils.stripAnsi(output).replace("\r", "\n").lines()
                .map { it.trim() }.filter { it in allowed }.distinct()
            if (lines.isEmpty()) return head
            return "$head: " + lines.joinToString(" ")
        }
    }

    init {
        // 在初始化时异步创建默认session
        coroutineScope.launch {
            try {
                Log.d(TAG, "Creating default session...")
                // 自动检测：如果有SSH配置则创建SSH会话，否则创建本地会话
                val sshConfig = sshConfigManager.getConfig()
                val isEnabled = sshConfigManager.isEnabled()
                if (sshConfig != null && isEnabled) {
                    Log.d(TAG, "Found SSH config, creating SSH session")
                    createNewSession("SSH")
                } else {
                    Log.d(TAG, "No SSH config, creating local session")
                    createNewSession("Local")
                }
                Log.d(TAG, "Default session created successfully")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create default session", e)
            }
        }
    }

    /**
     * 创建新会话 - 同步等待初始化完成
     * 自动检测终端类型：如果配置了SSH则使用SSH，否则使用本地终端
     * 
     * @param title 会话标题
     */
    suspend fun createNewSession(
        title: String? = null,
        terminalTypeOverride: TerminalType? = null,
        makeCurrent: Boolean = true,
        automation: Boolean = false
    ): TerminalSessionData {
        // 自动检测终端类型
        val terminalType = terminalTypeOverride ?: if (sshConfigManager.getConfig() != null && sshConfigManager.isEnabled()) {
            TerminalType.SSH
        } else {
            TerminalType.LOCAL
        }
        
        // Downloads may take minutes. The READY timeout measures shell startup only.
        check(initializeEnvironment()) { "Terminal environment initialization failed" }
        val newSession = sessionManager.createNewSession(title, terminalType, makeCurrent, automation)
        val startup = CompletableDeferred<Process?>()
        sessionStartups[newSession.id] = startup
        val wait = StartupWait()
        startupWaits[newSession.id] = wait

        // 异步初始化会话
        initializeSession(newSession.id, startup)

        // 等待会话初始化完成；shell 在就绪前退出、启动失败或会话被关闭时立即结束等待，并带上原因
        val outcome = try {
            withTimeoutOrNull(SESSION_INITIALIZATION_TIMEOUT_MS) {
                merge(
                    terminalState.map { state ->
                        val session = state.sessions.find { it.id == newSession.id }
                        when {
                            session == null || session.commandLifecycle.closed -> StartupOutcome.Stopped(wait.closedReason())
                            session.initState == com.ai.assistance.operit.terminal.data.SessionInitState.READY -> StartupOutcome.Ready
                            else -> null
                        }
                    },
                    flow { emit(StartupOutcome.Stopped(wait.failed.await())) },
                ).filterNotNull().first()
            }
        } catch (cancelled: CancellationException) {
            val terminated = closeSessionAndAwait(newSession.id, SESSION_CLOSE_TIMEOUT_MS)
            if (!terminated) {
                throw TerminalSessionCleanupPendingCancellationException(newSession.id, cancelled)
            }
            throw cancelled
        } finally {
            startupWaits.remove(newSession.id, wait)
        }

        if (outcome == null) {
            Log.e(TAG, "Session initialization timeout for session: ${newSession.id}")
            val terminated = closeSessionAndAwait(newSession.id, SESSION_CLOSE_TIMEOUT_MS)
            if (!terminated) {
                throw TerminalSessionCleanupPendingException(
                    newSession.id,
                    "Session initialization timeout; cleanup is still pending",
                )
            }
            throw Exception("Session initialization timeout")
        }
        // Ready only if it still is: the shell may have stopped, or the session been closed, meanwhile.
        val current = sessionManager.getSession(newSession.id)
        val failure = when {
            outcome is StartupOutcome.Stopped -> outcome.reason
            wait.reason != null -> wait.reason
            current == null || current.commandLifecycle.closed -> wait.closedReason()
            else -> null
        }
        failure?.let { reason ->
            // The reason carries only known messages (see startupExitReason): safe to log.
            Log.e(TAG, "Session ${newSession.id} stopped before it was ready")
            val terminated = closeSessionAndAwait(newSession.id, SESSION_CLOSE_TIMEOUT_MS)
            if (!terminated) {
                throw TerminalSessionCleanupPendingException(newSession.id, "$reason; cleanup is still pending")
            }
            throw Exception(reason)
        }

        Log.d(TAG, "Session ${newSession.id} initialized successfully")
        return current ?: newSession
    }

    private sealed interface StartupOutcome {
        object Ready : StartupOutcome
        class Stopped(val reason: String) : StartupOutcome
    }

    /** A session [createNewSession] waits for: what it printed so far, and why it stopped first. */
    private class StartupWait {
        /** Bounded to [STARTUP_OUTPUT_KEPT]; guarded by itself. */
        val output = StringBuilder()
        @Volatile var reason: String? = null
            private set
        val failed = CompletableDeferred<String>()

        @Synchronized
        fun fail(why: String) {
            if (reason != null) return
            reason = why
            failed.complete(why)
        }

        /** Closed before ready: the shell's own reason when it gave one first. */
        fun closedReason(): String = reason ?: "Terminal was closed before it was ready"
    }

    /** Ends [createNewSession]'s wait at once with [reason], if it is still waiting for [sessionId]. */
    private fun failStartup(sessionId: String, reason: String) {
        startupWaits[sessionId]?.fail(reason)
    }

    /**
     * 切换到会话
     */
    fun switchToSession(sessionId: String) {
        markAttached(sessionId)
        sessionManager.switchToSession(sessionId)
    }

    /**
     * 关闭会话
     */
    fun closeSession(sessionId: String) {
        sessionManager.closeSession(sessionId)
    }

    /** A one-run session before its run: its processes as (pid, start time). */
    class SessionUseMark internal constructor(internal val processes: Set<Pair<Int, Long>>)

    /**
     * [sessionId], a session no command was sent to yet, as it is now, to close it once its one run
     * is over ([closeSessionIfIdle]); null when it could never be told idle: SSH (the remote side is
     * not here), chroot or su (root processes are not all visible), used or taken over already, or
     * gone.
     */
    fun sessionUseMark(sessionId: String): SessionUseMark? {
        val session = sessionManager.getSession(sessionId) ?: return null
        if (session.terminalType != TerminalType.LOCAL || session.commandLifecycle.mayRunAsRoot) return null
        if (!unused(session, null)) return null
        val processes = session.pty?.sessionMembers() ?: return null
        return SessionUseMark(processes)
    }

    /**
     * Closes [sessionId] once its one run [commandId] is over: no other command was sent to it, it
     * was not taken over, it is not shown, nothing runs or waits in it, and it has no process [mark]
     * did not have (a server or other job the command left behind keeps it open). A run stopped
     * before its command was sent leaves the session unused: it is closed as such.
     * True when closed; false when only new processes keep it open (they may still be exiting);
     * null when it never will be (gone, used otherwise or taken over).
     */
    fun closeSessionIfIdle(sessionId: String, mark: SessionUseMark, commandId: String): Boolean? {
        val session = sessionManager.getSession(sessionId) ?: return null
        if (unused(session, null)) return if (closeSessionIfUnused(sessionId)) true else null
        if (!unused(session, commandId)) return null
        // Read outside the lock (it takes a while): anything started meanwhile came through a
        // command or input, which the check under the lock sees.
        val processes = session.pty?.sessionMembers() ?: return null
        if (!mark.processes.containsAll(processes)) return false
        return if (sessionManager.closeSession(sessionId) { unused(it, commandId) }) true else null
    }

    /** Closes [sessionId] if no command was ever sent to it and no one took it over. */
    fun closeSessionIfUnused(sessionId: String): Boolean =
        sessionManager.closeSession(sessionId) { unused(it, null) }

    /**
     * [sessionId] as it is now, to close it later once it sits quiet ([closeSessionIfQuiet]); null
     * when it could never be told quiet: SSH, chroot or su, gone, or already used or taken over
     * (whatever it started would count as its own). Taken right after a tool made it.
     */
    fun quietMark(sessionId: String): SessionUseMark? {
        val session = sessionManager.getSession(sessionId) ?: return null
        if (session.terminalType != TerminalType.LOCAL || session.commandLifecycle.mayRunAsRoot) return null
        fun fresh() = synchronized(session.commandLifecycle) {
            val lifecycle = session.commandLifecycle
            !lifecycle.closed && !lifecycle.attached && lifecycle.commandsSent == 0
        }
        if (!fresh()) return null
        val processes = session.pty?.sessionMembers() ?: return null
        return if (fresh()) SessionUseMark(processes) else null
    }

    /**
     * Closes [sessionId] if it sits quiet: not taken over or shown, nothing runs or waits in it, and
     * it has no process [mark] did not have (a server or job left running keeps it open), and
     * [stillWanted] holds at the end. A command sent while the processes are read keeps it open.
     * True when closed.
     */
    fun closeSessionIfQuiet(sessionId: String, mark: SessionUseMark, stillWanted: () -> Boolean = { true }): Boolean {
        val session = sessionManager.getSession(sessionId) ?: return false
        val sent = synchronized(session.commandLifecycle) {
            if (!quiet(session)) return false
            session.commandLifecycle.commandsSent
        }
        val processes = session.pty?.sessionMembers() ?: return false
        if (!mark.processes.containsAll(processes)) return false
        return sessionManager.closeSession(sessionId) {
            quiet(it) && it.commandLifecycle.commandsSent == sent && stillWanted()
        }
    }

    private fun quiet(session: TerminalSessionData): Boolean = synchronized(session.commandLifecycle) {
        val lifecycle = session.commandLifecycle
        !lifecycle.closed && !lifecycle.attached &&
            lifecycle.cancellingCommandId == null &&
            terminalState.value.currentSessionId != session.id &&
            !session.isInteractiveMode &&
            session.currentExecutingCommand?.isExecuting != true &&
            session.commandQueue.isEmpty()
    }

    /**
     * [session] is not taken over or shown, nothing runs or waits in it, and the commands sent to it
     * were none ([onlyCommand] null) or just [onlyCommand].
     */
    private fun unused(session: TerminalSessionData, onlyCommand: String?): Boolean = synchronized(session.commandLifecycle) {
        val lifecycle = session.commandLifecycle
        !lifecycle.closed && !lifecycle.attached &&
            lifecycle.commandsSent == (if (onlyCommand == null) 0 else 1) &&
            lifecycle.firstCommandId == onlyCommand &&
            lifecycle.cancellingCommandId == null &&
            terminalState.value.currentSessionId != session.id &&
            !session.isInteractiveMode &&
            session.currentExecutingCommand?.isExecuting != true &&
            session.commandQueue.isEmpty()
    }

    /** Someone opened or used [sessionId] by hand: it is theirs now and never closed for being idle. */
    private fun markAttached(sessionId: String?) {
        val session = sessionId?.let { sessionManager.getSession(it) } ?: return
        synchronized(session.commandLifecycle) { session.commandLifecycle.attached = true }
    }

    /** Close a session and wait until its current process has actually exited. */
    suspend fun closeSessionAndAwait(sessionId: String, timeoutMs: Long): Boolean {
        return closeSessionWithOutcomeAndAwait(sessionId, timeoutMs) !=
            TerminalSessionCloseOutcome.TERMINATION_TIMEOUT
    }

    /**
     * Atomically claim a visible session for manager-initiated close and report whether another
     * caller (notably the terminal UI) had already closed it.
     */
    suspend fun closeSessionWithOutcomeAndAwait(
        sessionId: String,
        timeoutMs: Long,
    ): TerminalSessionCloseOutcome {
        val startup = sessionStartups[sessionId]
        val publishedProcess =
            sessionProcesses[sessionId] ?: sessionManager.getSession(sessionId)?.terminalSession?.process
        val wasPresent = sessionManager.closeSession(sessionId)
        if (!wasPresent) {
            closeTerminalSession(sessionId)
        }
        val terminated = withContext(Dispatchers.IO + NonCancellable) {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                val process = publishedProcess ?: startup?.await() ?: sessionProcesses[sessionId]
                groupCloseJobs[sessionId]?.join()
                process?.destroy()
                while (process?.isAlive == true) delay(25L)
                if (process != null) {
                    sessionProcesses.remove(sessionId, process)
                    processReapJobs.remove(sessionId)?.cancel()
                }
                true
            } ?: false
        }
        return when {
            !terminated -> TerminalSessionCloseOutcome.TERMINATION_TIMEOUT
            wasPresent -> TerminalSessionCloseOutcome.CLOSED
            else -> TerminalSessionCloseOutcome.ALREADY_CLOSED
        }
    }

    /**
     * 会话关闭后的运行态清理（非持久化状态）。
     */
    fun onSessionClosed(sessionId: String) {
        outputProcessor.clearSessionState(sessionId)
    }

    internal fun finishClosedSession(session: TerminalSessionData) {
        outputProcessor.finishClosedSession(session, context.getString(R.string.terminal_exited_with_code, -1))
    }

    /** A queued timeout must never interrupt the command currently owning the PTY. */
    suspend fun cancelCommand(sessionId: String, commandId: String, settleMs: Long = 3_000L) {
        withContext(Dispatchers.IO + NonCancellable) {
            val original = sessionManager.getSession(sessionId) ?: return@withContext
            val wasQueued = synchronized(original.commandLifecycle) {
                val session = sessionManager.getSession(sessionId) ?: return@synchronized false
                if (session.commandQueue.removeAll { it.id == commandId }) {
                    queueCommandEvent(CommandExecutionEvent(commandId, sessionId, "", true, "cancelled"))
                    true
                } else {
                    false
                }
            }
            if (wasQueued) return@withContext
            original.commandLifecycle.cancellationMutex.withLock {
                val running = synchronized(original.commandLifecycle) {
                    val session = sessionManager.getSession(sessionId) ?: return@synchronized false
                    if (session.commandLifecycle.closed) return@synchronized false
                    val current = session.currentExecutingCommand
                    if (current?.id != commandId || !current.isExecuting) return@synchronized false
                    // Stop queue advancement before sending Ctrl+C. Do not let a delayed cancellation
                    // close the next command after the prompt returns.
                    session.commandLifecycle.cancellingCommandId = commandId
                    queueInput(session, "\u0003", "command-cancel")
                    true
                }
                if (!running) return@withContext
                val settled = withTimeoutOrNull(settleMs) {
                    while (true) {
                        val done = synchronized(original.commandLifecycle) {
                            val current = sessionManager.getSession(sessionId)?.currentExecutingCommand
                            current?.id != commandId || !current.isExecuting
                        }
                        if (done) break
                        delay(25)
                    }
                    true
                } == true
                if (!settled) {
                    // Keep admission/queue advancement blocked throughout process teardown.
                    closeSessionAndAwait(sessionId, 4_000L)
                } else {
                    synchronized(original.commandLifecycle) {
                        original.commandLifecycle.cancellingCommandId = null
                    }
                    processNextQueuedCommand(sessionId)
                }
            }
        }
    }
    
    /**
     * 保存会话的滚动位置
     */
    fun saveScrollOffset(sessionId: String, scrollOffset: Float) {
        sessionManager.saveScrollOffset(sessionId, scrollOffset)
    }
    
    /**
     * 获取会话的滚动位置
     */
    fun getScrollOffset(sessionId: String): Float {
        return sessionManager.getScrollOffset(sessionId)
    }

    private fun createBusyboxSymlinks() {
        val links = listOf(
            "awk", "ash", "basename", "bzip2", "curl", "cp", "chmod", "cut", "cat", "du", "dd",
            "find", "grep", "gzip", "hexdump", "head", "id", "lscpu", "mkdir", "realpath", "rm",
            "sed", "stat", "sh", "tr", "tar", "uname", "xargs", "xz", "xxd"
        )
        val busybox = File(binDir, "busybox")
        for (linkName in links) {
            try {
                createSymbolicLink(busybox, linkName, binDir, true)
                Log.d(TAG, "Created busybox link for '$linkName'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create link for '$linkName'", e)
            }
        }
        try {
            val fileLink = File(binDir, "file")
            if (!fileLink.exists()) {
                Files.createSymbolicLink(fileLink.toPath(), File("/system/bin/file").toPath())
                Log.d(TAG, "Created symlink for 'file'")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create symlink for 'file'", e)
        }
    }

    private fun writeInputToKernel(session: TerminalSessionData, input: String, source: String) {
        val writer = session.sessionWriter ?: return
        writer.write(input)
        writer.flush()
        Log.d(
            TAG,
            "Sent terminal input to kernel [source=$source, sessionId=${session.id}]: '${escapeInputForLog(input)}'"
        )
    }

    private class PendingInput(val text: String, val source: String, val onFailure: ((Exception) -> Unit)?)

    private val inputQueues = ConcurrentHashMap<String, kotlinx.coroutines.channels.Channel<PendingInput>>()

    /**
     * Writes [input] to the session's PTY in order, on one IO worker per session. A write blocks
     * while the shell is behind, and the shell falls behind while its echo is unread; the output
     * reader needs commandLifecycle to read it. So nothing may write while holding that lock: a long
     * command (a big heredoc) would fill the PTY and both would wait for each other forever.
     */
    private fun queueInput(
        session: TerminalSessionData,
        input: String,
        source: String,
        onFailure: ((Exception) -> Unit)? = null,
    ) {
        // Checked and made under one lock with closeTerminalSession, so a closed session never gets a new queue.
        val queue = synchronized(inputQueues) {
            val open = sessionManager.getSession(session.id)
            if (open == null || open.commandLifecycle.closed) return
            inputQueues.getOrPut(session.id) {
            kotlinx.coroutines.channels.Channel<PendingInput>(kotlinx.coroutines.channels.Channel.UNLIMITED).also { channel ->
                val id = session.id
                coroutineScope.launch(Dispatchers.IO) {
                    for (item in channel) {
                        // A session closed meanwhile takes nothing more.
                        val current = sessionManager.getSession(id)?.takeIf { !it.commandLifecycle.closed } ?: continue
                        try {
                            writeInputToKernel(current, item.text, item.source)
                        } catch (e: Exception) {
                            item.onFailure?.invoke(e) ?: Log.e(TAG, "Error writing terminal input [${item.source}]", e)
                        }
                    }
                }
            }
            }
        }
        queue.trySend(PendingInput(input, source, onFailure))
    }

    private fun escapeInputForLog(input: String): String {
        return buildString(input.length) {
            input.forEach { char ->
                when (char) {
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> {
                        if (char.isISOControl()) {
                            append("\\u")
                            append(char.code.toString(16).padStart(4, '0'))
                        } else {
                            append(char)
                        }
                    }
                }
            }
        }
    }

    /**
     * 发送命令
     */
    suspend fun sendCommand(command: String, commandId: String? = null): String {
        val actualCommandId = commandId ?: UUID.randomUUID().toString()
        val session = sessionManager.getCurrentSession() ?: return actualCommandId
        // Typed into the terminal shown to the user.
        markAttached(session.id)

        // Allow input during initialization (e.g. password prompt) or interactive mode
        val isInitializing = session.initState != SessionInitState.READY
        
        if (session.isInteractiveMode || isInitializing) {
            Log.d(TAG, "Session in interactive mode or initializing, sending as input: $command")
            sendInput(command + TERMINAL_ENTER)
            return actualCommandId
        }

        synchronized(session.commandLifecycle) {
            val session = sessionManager.getSession(session.id) ?: return actualCommandId
            if (session.commandLifecycle.closed) return actualCommandId
            session.commandLifecycle.noteCommandSent(actualCommandId)
            if (session.currentExecutingCommand?.isExecuting == true || session.commandLifecycle.cancellingCommandId != null) {
                // 有命令正在执行，将新命令加入队列
                session.commandQueue.add(QueuedCommand(actualCommandId, command))
                Log.d(TAG, "Command queued: $command (id: $actualCommandId). Queue size: ${session.commandQueue.size}")
            } else {
                // 没有命令在执行，直接执行
                executeCommandInternal(command, session, actualCommandId)
            }
        }
        return actualCommandId
    }

    /**
     * 向指定会话发送命令（不切换当前会话）
     */
    suspend fun sendCommandToSession(sessionId: String, command: String, commandId: String? = null): String {
        val actualCommandId = commandId ?: UUID.randomUUID().toString()
        val original = sessionManager.getSession(sessionId) ?: error("Terminal session is closed")

        synchronized(original.commandLifecycle) {
            val session = sessionManager.getSession(sessionId) ?: error("Terminal session is closed")
            check(!session.commandLifecycle.closed) { "Terminal session is closed" }
            session.commandLifecycle.noteCommandSent(actualCommandId)
            // Tool commands always queue; interactive keystrokes have their own input API.
            if (session.currentExecutingCommand?.isExecuting == true || session.commandLifecycle.cancellingCommandId != null) {
                // 有命令正在执行，将新命令加入队列
                session.commandQueue.add(QueuedCommand(actualCommandId, command))
                Log.d(TAG, "Command queued for session $sessionId: $command (id: $actualCommandId). Queue size: ${session.commandQueue.size}")
            } else {
                // 没有命令在执行，直接执行
                executeCommandInternal(command, session, actualCommandId)
            }
        }
        return actualCommandId
    }

    /**
     * 处理队列中的下一个命令
     */
    private suspend fun processNextQueuedCommand(sessionId: String) {
        val session = sessionManager.getSession(sessionId) ?: return

        synchronized(session.commandLifecycle) {
            val session = sessionManager.getSession(sessionId) ?: return
            if (session.commandLifecycle.closed || session.commandLifecycle.cancellingCommandId != null) return
            if (session.currentExecutingCommand?.isExecuting == true) {
                Log.w(TAG, "processNextQueuedCommand called, but a command is still executing. This should not happen.")
                return@synchronized
            }

            if (session.commandQueue.isNotEmpty()) {
                val nextCommand = session.commandQueue.removeAt(0)
                Log.d(TAG, "Processing next queued command: ${nextCommand.command} (id: ${nextCommand.id}). Queue size: ${session.commandQueue.size}")
                executeCommandInternal(nextCommand.command, session, nextCommand.id)
            }
        }
    }

    /**
     * 内部执行命令的函数, 必须在 commandLifecycle 锁内部调用
     */
    private fun executeCommandInternal(command: String, session: TerminalSessionData, commandId: String) {
            handleRegularCommand(command, session, commandId)
            logLifecycle("session=${session.id} command=$commandId submitted")
            try {
                session.commandLifecycle.latestScreen = null
                session.commandLifecycle.latestScreenFullscreen = false
                val protocol = session.commandLifecycle.protocol
                val submitted = if (session.automation && protocol.ready) protocol.command(command) else command
                val fullInput = "$submitted$TERMINAL_ENTER"
                queueInput(session, fullInput, "command") { e ->
                    Log.e(TAG, "Error sending command", e)
                    sessionManager.getSession(session.id)?.let { current ->
                        synchronized(current.commandLifecycle) { finishClosedSession(current) }
                    }
                    closeSession(session.id)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error sending command", e)
                finishClosedSession(session)
                closeSession(session.id)
            }
    }

    /**
     * 发送输入
     */
    fun sendInput(input: String, sessionId: String? = sessionManager.getCurrentSession()?.id) {
        markAttached(sessionId)
        coroutineScope.launch(Dispatchers.IO) {
            val session = sessionId?.let { sessionManager.getSession(it) } ?: return@launch

            try {
                queueInput(session, input, "direct-input")

                // 如果用户提供了交互式输入，则重置等待状态
                if (session.isWaitingForInteractiveInput) {
                    sessionManager.updateSession(session.id) {
                        it.copy(isWaitingForInteractiveInput = false)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error sending input", e)
            }
        }
    }

    /**
     * 发送中断信号
     */
    fun sendInterruptSignal(sessionId: String? = sessionManager.getCurrentSession()?.id) {
        markAttached(sessionId)
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val currentSession = sessionId?.let { sessionManager.getSession(it) }
                currentSession?.let {
                    queueInput(it, "\u0003", "interrupt")
                    Log.d(TAG, "Sent interrupt signal (Ctrl+C) to session ${it.id}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error sending interrupt signal", e)
            }
        }
    }

    private fun initializeSession(sessionId: String, startup: CompletableDeferred<Process?>) {
        coroutineScope.launch {
            val success = initializeEnvironment()
            if (success) {
                startSession(sessionId, startup)
            } else {
                failStartup(sessionId, "Terminal environment initialization failed")
                closingSessions.remove(sessionId)
                startup.complete(null)
                sessionStartups.remove(sessionId, startup)
            }
        }
    }

    private fun startSession(sessionId: String, startup: CompletableDeferred<Process?>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                Log.d(TAG, "Starting session...")
                if (closingSessions.contains(sessionId)) {
                    closingSessions.remove(sessionId)
                    startup.complete(null)
                    return@launch
                }
                val session = sessionManager.getSession(sessionId) ?: run {
                    startup.complete(null)
                    return@launch
                }
                val provider = getTerminalProvider(session.terminalType)
                // The mode the start script was written with, read once: recorded and handed to the
                // shell, so the two agree even if the script is rewritten meanwhile.
                val chroot = scriptChroot ?: prefs.getBoolean("chroot_enabled", false)
                session.commandLifecycle.mayRunAsRoot = chroot

                // 启动终端会话
                val result = if (provider is LocalTerminalProvider) {
                    provider.startSession(sessionId, session.automation, chroot)
                } else provider.startSession(sessionId)
                val (terminalSession, pty) = result.getOrThrow()
                sessionProviders[sessionId] = provider
                if (provider is LocalTerminalProvider) localPtys[sessionId] = pty
                sessionProcesses[sessionId] = terminalSession.process
                if (closingSessions.contains(sessionId) || sessionManager.getSession(sessionId) == null) {
                    closeTerminalSession(sessionId)
                    startup.complete(terminalSession.process)
                    return@launch
                }
                startup.complete(terminalSession.process)
                val sessionWriter = terminalSession.stdin.writer()
                // If the shell stops before it is ready, what it printed (kept in the wait) says why.
                fun reportStartupExit() {
                    val wait = startupWaits[sessionId] ?: return
                    val exitCode = if (terminalSession.process.isAlive) null
                        else runCatching { terminalSession.process.exitValue() }.getOrNull()
                    val output = synchronized(wait.output) { wait.output.toString() }
                    wait.fail(startupExitReason(exitCode, output))
                }

                // 启动读取协程
                val readJob = launch(ptyReadDispatcher, start = CoroutineStart.LAZY) {
                    var reachedEof = false
                    var readFailure: Exception? = null
                    try {
                        terminalSession.stdout.reader(Charsets.UTF_8).use { inputStream ->
                            val buffer = CharArray(4096)
                            var bytesRead: Int
                            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                                val chunk = String(buffer, 0, bytesRead)
                                Log.d(TAG, "Read chunk: '$chunk'")
                                startupWaits[sessionId]?.output?.let { kept ->
                                    synchronized(kept) {
                                        kept.append(chunk)
                                        if (kept.length > STARTUP_OUTPUT_KEPT) {
                                            kept.delete(0, kept.length - STARTUP_OUTPUT_KEPT)
                                        }
                                    }
                                }
                                synchronized(session.commandLifecycle) {
                                    if (!session.commandLifecycle.closed) {
                                        outputProcessor.processOutput(sessionId, chunk, sessionManager)
                                    }
                                }
                            }
                            reachedEof = true
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        readFailure = e
                    } finally {
                        if (closingSessions.contains(sessionId) || session.commandLifecycle.closed) {
                            return@launch
                        }
                        if (reachedEof || readFailure != null || !terminalSession.process.isAlive) {
                            logLifecycle(
                                "session=$sessionId readerStopped eof=$reachedEof processAlive=${terminalSession.process.isAlive}",
                                readFailure
                            )
                            // PTY EOF/EIO may arrive just before waitpid can observe the exit.
                            // Bound the grace period; a broken output pipe must still retire.
                            withContext(NonCancellable) {
                                withTimeoutOrNull(500L) {
                                    while (terminalSession.process.isAlive) delay(25)
                                }
                            }
                            reportStartupExit()
                            handleTerminalSessionExit(sessionId, terminalSession)
                            // A dead reader cannot safely service any subsequent command.
                            retireTerminalOutput(sessionId, pty)
                        }
                    }
                }
                val exitJob = launch(start = CoroutineStart.LAZY) {
                    val drained = awaitTerminalExit({ terminalSession.process.isAlive }, readJob)
                    logLifecycle("session=$sessionId processExited outputDrained=$drained")
                    reportStartupExit()
                    handleTerminalSessionExit(sessionId, terminalSession)
                    withContext(NonCancellable) {
                        readJob.cancel()
                        retireTerminalOutput(sessionId, pty)
                    }
                }
                readJob.invokeOnCompletion { closingSessions.remove(sessionId) }

                // 更新会话信息
                sessionManager.updateSession(sessionId) { session ->
                    session.copy(
                        terminalSession = terminalSession,
                        pty = pty,
                        sessionWriter = sessionWriter,
                        readJob = readJob,
                        exitJob = exitJob
                    )
                }
                if (sessionManager.getSession(sessionId) == null) {
                    readJob.cancel()
                    exitJob.cancel()
                    closeTerminalSession(sessionId)
                } else {
                    logLifecycle("session=$sessionId started automation=${session.automation}")
                    readJob.start()
                    exitJob.start()
                }
            } catch (e: Exception) {
                // Only the error's type: its message (an SSH host, a path) may not go out or into logs.
                failStartup(sessionId, "Terminal could not start (${e.javaClass.simpleName})")
                startup.complete(sessionProcesses[sessionId])
                if (sessionManager.getSession(sessionId) == null) {
                    sessionProcesses[sessionId]?.let { process ->
                        destroyAndReapSessionProcess(sessionId, process)
                    }
                    closingSessions.remove(sessionId)
                }
                Log.e(TAG, "Error starting session", e)
            } finally {
                sessionStartups.remove(sessionId, startup)
            }
        }
    }

    private fun handleTerminalSessionExit(sessionId: String, terminalSession: TerminalSession) {
        if (sessionManager.getSession(sessionId) == null) {
            return
        }

        val exitCode =
            if (terminalSession.process.isAlive) {
                null
            } else {
                runCatching { terminalSession.process.waitFor() }
                    .getOrElse {
                        Log.w(TAG, "Failed to read exit code for session $sessionId", it)
                        -1
                    }.takeIf { it >= 0 }
            }

        logLifecycle("session=$sessionId completed exitCode=$exitCode")
        val session = sessionManager.getSession(sessionId) ?: return
        synchronized(session.commandLifecycle) {
          logLifecycle(
              "session=$sessionId command=${session.currentExecutingCommand?.id} " +
                  "pending=${session.commandQueue.size} alreadyClosed=${session.commandLifecycle.closed}"
          )
          outputProcessor.handleSessionExit(
            sessionId = sessionId,
            message = if (exitCode == null) context.getString(R.string.terminal_exited_code_unknown)
                else context.getString(R.string.terminal_exited_with_code, exitCode),
            sessionManager = sessionManager,
            sessionExitCode = exitCode
          )
        }
    }

    private suspend fun retireTerminalOutput(sessionId: String, pty: Pty) =
        withContext(NonCancellable) {
            try {
                closeTerminalSession(sessionId)
                groupCloseJobs[sessionId]?.join()
            } finally {
                runCatching { pty.destroy() }
                    .onFailure { logLifecycle("session=$sessionId outputCloseFailed", it) }
                sessionManager.releaseExitedSession(sessionId)
                onSessionClosed(sessionId)
                closingSessions.remove(sessionId)
            }
        }
    
    /**
     * 获取或创建单例的终端提供者
     */
    private suspend fun getTerminalProvider(): TerminalProvider {
        providerMutex.withLock {
            if (terminalProvider == null) {
                val sshConfig = sshConfigManager.getConfig()
                val provider = if (sshConfig != null && sshConfigManager.isEnabled()) {
                    Log.d(TAG, "Creating singleton SSH terminal provider")
                    SSHTerminalProvider(context, sshConfig, this)
                } else {
                    Log.d(TAG, "Creating singleton local terminal provider")
                    LocalTerminalProvider(context)
                }
                provider.connect().getOrThrow()
                terminalProvider = provider
            }
        }
        return terminalProvider!!
    }

    private suspend fun getTerminalProvider(terminalType: TerminalType): TerminalProvider {
        if (terminalType != TerminalType.LOCAL) return getTerminalProvider()
        providerMutex.withLock {
            val existingDefault = terminalProvider
            if (existingDefault is LocalTerminalProvider) return existingDefault
            if (localTerminalProvider == null) {
                localTerminalProvider = LocalTerminalProvider(context).also { provider ->
                    provider.connect().getOrThrow()
                }
            }
            return localTerminalProvider!!
        }
    }

    suspend fun initializeEnvironment(): Boolean {
        envInitMutex.lock()
        try {
            if (isEnvInitialized) {
                return withContext(Dispatchers.IO) {
                    try {
                        writeStartScriptAtomically()
                        true
                    } catch (e: Exception) {
                        Log.e(TAG, "Environment script refresh failed", e)
                        false
                    }
                }
            }

            val success = withContext(Dispatchers.IO) {
                try {
                    Log.d(TAG, "Starting environment initialization...")

                    // 1. Create necessary directories
                    createDirectories()

                    // 2. Link native libraries
                    linkNativeLibs()
                    createBusyboxSymlinks()

                    // 3. Extract assets
                    extractAssets()

                    // 4. Generate and write startup script
                    writeStartScriptAtomically()


                    Log.d(TAG, "Environment initialization completed successfully.")
                    true
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Environment initialization failed", e)
                    false
                }
            }
            if (success) {
                isEnvInitialized = true
            }
            return success
        } finally {
            envInitMutex.unlock()
        }
    }

    private fun createDirectories() {
        if (!usrDir.exists()) {
            usrDir.mkdirs()
        }
        if (!binDir.exists()) {
            binDir.mkdirs()
            Log.d(TAG, "Created bin directory at: ${binDir.absolutePath}")
        }
        File(filesDir, "tmp").mkdirs()
    }

    private fun linkNativeLibs() {
        Log.d(TAG, "Linking native libraries from: $nativeLibDir")

        val nativeLibDirFile = File(nativeLibDir)
        if (!nativeLibDirFile.exists() || !nativeLibDirFile.isDirectory) {
            Log.e(TAG, "Native library directory not found or is not a directory.")
            return
        }

        Log.d(TAG, "Native lib directory contents:")
        nativeLibDirFile.listFiles()?.forEach { file ->
            Log.d(TAG, "  - ${file.name} (file ${file.length()} bytes)")
        }

        val busybox = File(binDir, "busybox")

        // First, we need to link busybox itself so we can use it.
        val busyboxSo = File(nativeLibDir, "libbusybox.so")
        Log.d(TAG, "Checking busybox: libbusybox.so exists = ${busyboxSo.exists()}, busybox exists = ${busybox.exists()}")

        if (!busyboxSo.exists()) {
            Log.e(TAG, "libbusybox.so not found, cannot create busybox link")
            return
        }

        // Always ensure proper busybox link - remove any existing file/broken link first
        try {
            val link = busybox.toPath()
            val target = busyboxSo.toPath()

            // Delete existing file/broken link if it exists to prevent FileAlreadyExistsException
            Files.deleteIfExists(link)

            // CRITICAL: Set execute permission on the target .so file before creating symlink
            busyboxSo.setExecutable(true, false)

            // Create the symbolic link
            Files.createSymbolicLink(link, target)
            Log.d(TAG, "Created busybox symbolic link using Java NIO")

            // Verify the link was created successfully and is functional
            if (busybox.exists() && busybox.canExecute()) {
                Log.d(TAG, "Verification: busybox link exists and is executable at ${busybox.absolutePath}")
            } else {
                Log.e(TAG, "Verification failed: busybox link not functional after creation")
                return
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create busybox link using Java NIO", e)
            return
        }

        try {
            Files.deleteIfExists(File(binDir, "libtalloc.so.2").toPath())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove stale libtalloc link", e)
        }

        // Symlink other binaries
        val libraries = mapOf(
            "liboperit_proot.so" to "proot",
            "liboperit_loader.so" to "loader",
            "liboperit_proot_net.so" to "proot-net",
            "liboperit_loader_net.so" to "loader-net",
            "libbash.so" to "bash",
            "libsudo.so" to "sudo"
        )

        libraries.forEach { (libName, linkName) ->
            val libFile = File(nativeLibDir, libName)
            val linkFile = File(binDir, linkName)

            Log.d(TAG, "Checking $libName at ${libFile.absolutePath}, exists: ${libFile.exists()}")

            if (!libFile.exists()) {
                Log.w(TAG, "Native library not found: $libName")
                return@forEach
            }

            // Always ensure proper link - remove any existing file/broken link first
            try {
                val link = linkFile.toPath()
                val target = libFile.toPath()

                // Delete existing file/broken link if it exists to prevent FileAlreadyExistsException
                Files.deleteIfExists(link)

                // CRITICAL: Set execute permission on the target .so file before creating symlink
                libFile.setExecutable(true, false)

                // Create the symbolic link
                Files.createSymbolicLink(link, target)
                Log.d(TAG, "Created $linkName symbolic link using Java NIO")

                // Verify the link was created successfully and is executable
                if (linkFile.exists() && linkFile.canExecute()) {
                    Log.d(TAG, "Verification: $linkName link exists and is executable at ${linkFile.absolutePath}")
                } else {
                    Log.w(TAG, "Verification failed: $linkName link not executable after creation")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create $linkName link using Java NIO", e)
            }
        }
    }

    @Throws(IOException::class)
    private fun createSymbolicLink(target: File, linkName: String, linkDir: File, force: Boolean) {
        val linkFile = File(linkDir, linkName)

        // Use relative path for target if it's in the same directory
        val targetPath = if (target.parentFile == linkDir) {
            Paths.get(target.name)
        } else {
            target.toPath()
        }

        if (force) {
            Files.deleteIfExists(linkFile.toPath())
        }
        Files.createSymbolicLink(linkFile.toPath(), targetPath)
    }

    private suspend fun extractAssets() {
        try {
            val assets = listOf(
                UBUNTU_FILENAME,
                "setup_fake_sysdata.sh"
            )
            assets.forEach { assetName ->
                val assetFile = File(filesDir, assetName)
                if (assetName == UBUNTU_FILENAME) {
                    val rootfs = File(usrDir, "var/lib/proot-distro/installed-rootfs/ubuntu")
                    // Match the install script, including installations predating the marker.
                    val installed = File(rootfs, ".operit_installed_ok").isFile ||
                        File(rootfs, "etc/issue.net").isFile
                    if (installed) return@forEach
                    val preparer = ubuntuArchivePreparer
                    if (preparer != null) {
                        preparer(context, assetFile)
                        check(assetFile.isFile && assetFile.length() > 0L) { "Ubuntu archive was not prepared" }
                        return@forEach
                    }
                }
                // 强制更新脚本文件，大文件只在不存在时提取
                val shouldExtract = !assetFile.exists() || assetName == "setup_fake_sysdata.sh"

                if (shouldExtract) {
                    if (assetName.endsWith(".sh")) {
                        context.assets.open(assetName).use { input ->
                            val raw = input.readBytes()
                            val text = raw.toString(Charsets.UTF_8)
                            val normalized =
                                text
                                    .removePrefix("\uFEFF")
                                    .replace("\r\n", "\n")
                                    .replace("\r", "\n")
                            assetFile.writeText(normalized, Charsets.UTF_8)
                        }
                    } else {
                        context.assets.open(assetName).use { input ->
                            assetFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                    Log.d(TAG, "Extracted $assetName")
                } else {
                    Log.d(TAG, "Asset $assetName already exists.")
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to extract assets", e)
            throw e
        }
    }

    private fun generateStartScript(chroot: Boolean): String {
        val ubuntuName = UBUNTU_FILENAME.replace(Regex("-pd.*"), "")
        val tmpDir = File(filesDir, "tmp").absolutePath
        val binDir = binDir.absolutePath
        val homeDir = filesDir.absolutePath
        val usrDir = usrDir.absolutePath
        val prootDistroPath = "$usrDir/var/lib/proot-distro"
        val ubuntuPath = "$prootDistroPath/installed-rootfs/ubuntu"
        val operitPackage = context.packageName
        val operitDataDir = context.applicationInfo.dataDir
        val currentEmulatedStoragePath = PRootMountMapping.currentEmulatedStoragePath()
        val currentUserDataRootPath = PRootMountMapping.currentUserDataRootPath()
        val operitUserDataMountPath = "$currentUserDataRootPath/$operitPackage"
        val operitLegacyDataMountPath = "/data/data/$operitPackage"

        // 获取当前选择的源
        val aptSource = sourceManager.getSelectedSource(PackageManagerType.APT)
        val pipSource = sourceManager.getSelectedSource(PackageManagerType.PIP)
        val npmSource = sourceManager.getSelectedSource(PackageManagerType.NPM)
        val rustSource = sourceManager.getSelectedSource(PackageManagerType.RUST)

        val common = """
        export TMPDIR=$tmpDir
        export BIN=$binDir
        export HOME=$homeDir
        export UBUNTU_PATH=$ubuntuPath
        export UBUNTU=$UBUNTU_FILENAME
        export UBUNTU_NAME=$ubuntuName
        export USE_CHROOT=${if (chroot) "1" else "0"}
        export OPERIT_UID=$(id -u)
        export OPERIT_GID=$(id -g)
        export OPERIT_GROUPS=$(id -G | tr ' ' ',')
        export L_NOT_INSTALLED="not installed"
        export L_INSTALLING="installing"
        export L_INSTALLED="installed"
        clear_lines(){
          printf "\\033[1A" # Move cursor up one line
          printf "\\033[K"  # Clear the line
          printf "\\033[1A" # Move cursor up one line
          printf "\\033[K"  # Clear the line
        }
        progress_echo(){
          echo -e "\\033[31m- ${'$'}@\\033[0m"
          echo "${'$'}@" > "${'$'}TMPDIR/progress_des"
        }
        bump_progress(){
          current=0
          if [ -f "${'$'}TMPDIR/progress" ]; then
            current=${'$'}(cat "${'$'}TMPDIR/progress" 2>/dev/null || echo 0)
          fi
          next=${'$'}((current + 1))
          printf "${'$'}next" > "${'$'}TMPDIR/progress"
        }
        write_default_dns(){
          target_file="${'$'}1"
          if [ -z "${'$'}target_file" ]; then
            return 1
          fi
          cat > "${'$'}target_file" <<'EOF'
nameserver 8.8.8.8
nameserver 1.1.1.1
nameserver 223.5.5.5
nameserver 223.6.6.6
nameserver 119.29.29.29
nameserver 180.76.76.76
EOF
        }
        can_access_bind_source(){
          bind_source="${'$'}1"
          if [ -z "${'$'}bind_source" ]; then
            return 1
          fi
          if [ ! -e "${'$'}bind_source" ] && [ ! -L "${'$'}bind_source" ]; then
            return 1
          fi
          "${'$'}BIN/busybox" ls -Ld "${'$'}bind_source" >/dev/null 2>&1
        }
        append_proot_bind_arg(){
          bind_source="${'$'}1"
          bind_target="${'$'}2"
          if ! can_access_bind_source "${'$'}bind_source"; then
            return 0
          fi
          if [ -z "${'$'}bind_target" ] || [ "${'$'}bind_source" = "${'$'}bind_target" ]; then
            PROOT_BIND_ARGS="${'$'}PROOT_BIND_ARGS -b ${'$'}bind_source"
          else
            PROOT_BIND_ARGS="${'$'}PROOT_BIND_ARGS -b ${'$'}bind_source:${'$'}bind_target"
          fi
        }
        run_proot_binary(){
          # With Orbit Proxy on, nothing of Ubuntu runs outside the PRoot that sends its network
          # through it, not even the startup probes.
          # -f, not -x: this bash's -x reports no file as executable on Android, not even /system/bin/sh.
          if [ -n "${'$'}OPERIT_NET_GUARD" ]; then
            if [ ! -f "${'$'}BIN/proot-net" ] || [ ! -f "${'$'}BIN/loader-net" ]; then
              echo "${'$'}OPERIT_NET_GUARD_MISSING" >&2
              return 1
            fi
            LD_LIBRARY_PATH= PROOT_LOADER="${'$'}BIN/loader-net" "${'$'}BIN/proot-net" --orbit-net="${'$'}OPERIT_NET_GUARD" "${'$'}@"
            return
          fi
          LD_LIBRARY_PATH= "${'$'}BIN/proot" "${'$'}@"
        }
        exec_proot_binary(){
          # With Orbit Proxy on, the shell runs only in the PRoot that sends its network through it.
          if [ -n "${'$'}OPERIT_NET_GUARD" ]; then
            if [ ! -f "${'$'}BIN/proot-net" ] || [ ! -f "${'$'}BIN/loader-net" ]; then
              echo "${'$'}OPERIT_NET_GUARD_MISSING" >&2
              return 1
            fi
            LD_LIBRARY_PATH= PROOT_LOADER="${'$'}BIN/loader-net" exec "${'$'}BIN/proot-net" --orbit-net="${'$'}OPERIT_NET_GUARD" "${'$'}@"
            return 1
          fi
          LD_LIBRARY_PATH= exec "${'$'}BIN/proot" "${'$'}@"
        }
        LAST_PROOT_PROBE_STATUS=0
        LAST_PROOT_PROBE_OUTPUT=""
        LAST_PROOT_PROBE_ARGS=""
        run_proot_probe(){
          LAST_PROOT_PROBE_ARGS="${'$'}*"
          if [ "${'$'}PROOT_LINK2SYMLINK" = "1" ]; then
            LAST_PROOT_PROBE_OUTPUT="${'$'}(
              run_proot_binary \
                -v 1 \
                -0 \
                -r "${'$'}UBUNTU_PATH" \
                --link2symlink \
                "${'$'}@" \
                -w /root \
                /usr/bin/env -i \
                  HOME=/root \
                  TERM=xterm-256color \
                  LANG=en_US.UTF-8 \
                  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
                  /bin/bash --noprofile --norc -c 'exit 0' 2>&1
            )"
            LAST_PROOT_PROBE_STATUS="${'$'}?"
          else
            LAST_PROOT_PROBE_OUTPUT="${'$'}(
              run_proot_binary \
                -v 1 \
                -0 \
                -r "${'$'}UBUNTU_PATH" \
                "${'$'}@" \
                -w /root \
                /usr/bin/env -i \
                  HOME=/root \
                  TERM=xterm-256color \
                  LANG=en_US.UTF-8 \
                  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
                  /bin/bash --noprofile --norc -c 'exit 0' 2>&1
            )"
            LAST_PROOT_PROBE_STATUS="${'$'}?"
          fi
          return "${'$'}LAST_PROOT_PROBE_STATUS"
        }
        print_last_proot_probe_failure(){
          echo "PRoot startup probe failed."
          echo "exit_code=${'$'}LAST_PROOT_PROBE_STATUS"
          echo "ubuntu_path=${'$'}UBUNTU_PATH"
          echo "proot_loader=${'$'}{PROOT_LOADER:-<unset>}"
          echo "proot_no_seccomp=${'$'}{PROOT_NO_SECCOMP:-<unset>}"
          echo "ld_library_path=${'$'}{LD_LIBRARY_PATH:-<unset>}"
          echo "proot_exec_ld_library_path=<empty>"
          echo "proot_link2symlink=${'$'}PROOT_LINK2SYMLINK"
          if [ -n "${'$'}PROOT_BIND_ARGS" ]; then
            echo "bind_args=${'$'}PROOT_BIND_ARGS"
          else
            echo "bind_args=<none>"
          fi
          if [ -n "${'$'}LAST_PROOT_PROBE_ARGS" ]; then
            echo "extra_args=${'$'}LAST_PROOT_PROBE_ARGS"
          else
            echo "extra_args=<none>"
          fi
          echo "--- proot stdout/stderr begin ---"
          if [ -n "${'$'}LAST_PROOT_PROBE_OUTPUT" ]; then
            printf '%s\n' "${'$'}LAST_PROOT_PROBE_OUTPUT"
          else
            echo "<empty>"
          fi
          echo "--- proot stdout/stderr end ---"
        }
        probe_proot_link2symlink(){
          run_proot_binary \
            -v 1 \
            -0 \
            -r "${'$'}UBUNTU_PATH" \
            --link2symlink \
            -w /root \
            /usr/bin/env -i \
              HOME=/root \
              TERM=xterm-256color \
              LANG=en_US.UTF-8 \
              PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
              /bin/bash --noprofile --norc -c 'exit 0' >/dev/null 2>&1
        }
        probe_and_append_bind_arg(){
          bind_source="${'$'}1"
          bind_target="${'$'}2"
          if ! can_access_bind_source "${'$'}bind_source"; then
            return 0
          fi

          candidate_bind_args="-b ${'$'}bind_source"
          if [ -n "${'$'}bind_target" ] && [ "${'$'}bind_source" != "${'$'}bind_target" ]; then
            candidate_bind_args="-b ${'$'}bind_source:${'$'}bind_target"
          fi

          if [ -n "${'$'}PROOT_BIND_ARGS" ]; then
            set -- ${'$'}PROOT_BIND_ARGS ${'$'}candidate_bind_args
          else
            set -- ${'$'}candidate_bind_args
          fi

          if run_proot_probe "${'$'}@"; then
            append_proot_bind_arg "${'$'}bind_source" "${'$'}bind_target"
          fi
        }
        resolve_proot_runtime(){
          PROOT_LINK2SYMLINK=0
          PROOT_BIND_ARGS=""

          if ! run_proot_probe; then
            print_last_proot_probe_failure
            return 1
          fi

          if probe_proot_link2symlink; then
            PROOT_LINK2SYMLINK=1
          fi
          return 0
        }
        """.trimIndent()

        val installUbuntu = """
        install_ubuntu(){
          OK_FILE="${'$'}UBUNTU_PATH/.operit_installed_ok"
          LOCK_DIR="${'$'}UBUNTU_PATH.install.lock"
          LOCK_PID_FILE="${'$'}LOCK_DIR/pid"
          TMP_DIR="${'$'}UBUNTU_PATH.install.tmp"

          UBUNTU_PARENT="${'$'}{UBUNTU_PATH%/*}"
          mkdir -p "${'$'}UBUNTU_PARENT" 2>/dev/null

          attempt=0
          while true; do
            if mkdir "${'$'}LOCK_DIR" 2>/dev/null; then
              echo "${'$'}${'$'}" > "${'$'}LOCK_PID_FILE" 2>/dev/null || true
              break
            fi

            if [ -f "${'$'}LOCK_PID_FILE" ]; then
              lock_pid=${'$'}(cat "${'$'}LOCK_PID_FILE" 2>/dev/null)
              if [ -z "${'$'}lock_pid" ]; then
                if [ "${'$'}attempt" -gt 2 ]; then
                  rm -rf "${'$'}LOCK_DIR" 2>/dev/null
                  continue
                fi
              elif ! kill -0 "${'$'}lock_pid" 2>/dev/null; then
                rm -rf "${'$'}LOCK_DIR" 2>/dev/null
                continue
              fi
            else
              if [ "${'$'}attempt" -gt 2 ]; then
                rm -rf "${'$'}LOCK_DIR" 2>/dev/null
                continue
              fi
            fi

            attempt=${'$'}((attempt + 1))
            if [ "${'$'}attempt" -gt 120 ]; then
              progress_echo "Ubuntu install lock timeout"
              return 1
            fi
            sleep 1
          done

          cleanup_install(){
            rm -rf "${'$'}TMP_DIR" 2>/dev/null
            rm -rf "${'$'}LOCK_DIR" 2>/dev/null
          }
          trap 'cleanup_install' EXIT INT TERM

          if [ -f "${'$'}OK_FILE" ]; then
            VERSION=`cat ${'$'}UBUNTU_PATH/etc/issue.net 2>/dev/null`
            progress_echo "Ubuntu ${'$'}L_INSTALLED -> ${'$'}VERSION"
          else
            if [ -f "${'$'}UBUNTU_PATH/etc/issue.net" ]; then
              echo "ok" > "${'$'}OK_FILE" 2>/dev/null || true
              VERSION=`cat ${'$'}UBUNTU_PATH/etc/issue.net 2>/dev/null`
              progress_echo "Ubuntu ${'$'}L_INSTALLED -> ${'$'}VERSION"
            else
              progress_echo "Ubuntu ${'$'}L_NOT_INSTALLED, ${'$'}L_INSTALLING..."
              if [ ! -f "${'$'}HOME/${'$'}UBUNTU" ]; then
                cleanup_install
                trap - EXIT INT TERM
                return 1
              fi
              rm -rf "${'$'}TMP_DIR" 2>/dev/null
              mkdir -p "${'$'}TMP_DIR" 2>/dev/null
              progress_echo "Extracting Ubuntu rootfs..."
              busybox tar xf "${'$'}HOME/${'$'}UBUNTU" -C "${'$'}TMP_DIR"/ >/dev/null 2>&1
              if [ ${'$'}? -ne 0 ]; then
                cleanup_install
                trap - EXIT INT TERM
                return 1
              fi
              echo "Extraction complete"
              if [ -d "${'$'}TMP_DIR/${'$'}UBUNTU_NAME" ]; then
                mv "${'$'}TMP_DIR/${'$'}UBUNTU_NAME"/* "${'$'}TMP_DIR"/ 2>/dev/null
                rm -rf "${'$'}TMP_DIR/${'$'}UBUNTU_NAME" 2>/dev/null
              fi

              mkdir -p "${'$'}TMP_DIR/root" 2>/dev/null
              echo 'export ANDROID_DATA=/home/' >> "${'$'}TMP_DIR/root/.bashrc"
              mkdir -p "${'$'}TMP_DIR/etc" 2>/dev/null
              write_default_dns "${'$'}TMP_DIR/etc/resolv.conf"
              echo "ok" > "${'$'}TMP_DIR/.operit_installed_ok" 2>/dev/null || true

              rm -rf "${'$'}UBUNTU_PATH" 2>/dev/null
              mv "${'$'}TMP_DIR" "${'$'}UBUNTU_PATH" 2>/dev/null
              if [ ${'$'}? -ne 0 ]; then
                cleanup_install
                trap - EXIT INT TERM
                return 1
              fi
              rm -f "${'$'}HOME/${'$'}UBUNTU" 2>/dev/null
            fi
          fi

          mkdir -p ${'$'}UBUNTU_PATH/etc 2>/dev/null
          write_default_dns "${'$'}UBUNTU_PATH/etc/resolv.conf"

          rm -rf "${'$'}LOCK_DIR" 2>/dev/null
          trap - EXIT INT TERM
        }
        """.trimIndent()

        val configureSources = """
        configure_sources(){
          # 配置APT源
          cat <<'EOF' > ${'$'}UBUNTU_PATH/etc/apt/sources.list
        # From Operit Settings - ${aptSource.name}
        deb ${aptSource.url} noble main restricted universe multiverse
        deb ${aptSource.url} noble-updates main restricted universe multiverse
        deb ${aptSource.url} noble-backports main restricted universe multiverse
        EOF
          
          # 配置Pip/Uv源
          mkdir -p ${'$'}UBUNTU_PATH/root/.config/pip 2>/dev/null
          echo '[global]' > ${'$'}UBUNTU_PATH/root/.config/pip/pip.conf
          echo 'index-url = ${pipSource.url}' >> ${'$'}UBUNTU_PATH/root/.config/pip/pip.conf
          
          mkdir -p ${'$'}UBUNTU_PATH/root/.config/uv 2>/dev/null
          echo 'index-url = "${pipSource.url}"' > ${'$'}UBUNTU_PATH/root/.config/uv/uv.toml
          
          # 配置NPM源
          mkdir -p ${'$'}UBUNTU_PATH/root 2>/dev/null
          echo 'registry=${npmSource.url}' > ${'$'}UBUNTU_PATH/root/.npmrc
        }
        """.trimIndent()

        val fixPermissions = """
        fix_permissions(){
          echo "Fixing permissions..."
          # Fix "cannot find name for group ID" warnings
          # Append Android groups to Ubuntu /etc/group
          current_groups=$(id -G)
          for gid in ${'$'}current_groups; do
            if ! grep -q ":${'$'}gid:" ${'$'}UBUNTU_PATH/etc/group; then
              echo "android_group_${'$'}gid:x:${'$'}gid:" >> ${'$'}UBUNTU_PATH/etc/group
            fi
          done
          echo "Permissions fixed."
        }
        """.trimIndent()

        // 读取共享tmp设置
        val sharedTmpEnabled = prefs.getBoolean("shared_tmp_enabled", true)
        val prootBindSetup = PRootMountMapping.buildRuntimeBindMounts(
            homeDir = homeDir,
            appDataDir = operitDataDir,
            packageName = operitPackage,
            chrootEnabled = false
        ).toMutableList().apply {
            if (sharedTmpEnabled) {
                add(4, PRootBindMount(tmpDir, "/dev/shm"))
            }
        }.joinToString(separator = "\n") { mount ->
            "          probe_and_append_bind_arg \"${mount.sourcePath}\" \"${mount.targetPath}\""
        }
        
        val loginUbuntu = """
        login_ubuntu(){
          COMMAND_TO_EXEC="$1"
          if [ -z "${'$'}COMMAND_TO_EXEC" ]; then
            COMMAND_TO_EXEC="/bin/bash -il"
          fi

          # Setup fake sysdata
          if [ "${'$'}USE_CHROOT" != "1" ]; then
            export INSTALLED_ROOTFS_DIR=$(dirname "${'$'}UBUNTU_PATH")
            export distro_name=$(basename "${'$'}UBUNTU_PATH")
            
            if [ -f "${'$'}HOME/setup_fake_sysdata.sh" ]; then
                source "${'$'}HOME/setup_fake_sysdata.sh"
                setup_fake_sysdata
            fi
          fi

          # 使用 proot 直接进入解压的 Ubuntu 根文件系统。
          # - 清理并设置 PATH，避免继承宿主 PATH 造成命令找不到或混用 busybox。
          # - 绑定常见伪文件系统、外部存储与 Operit 应用沙箱，保障交互和软件包管理工作正常。
          # 在 proot 环境中创建必要的目录
          mkdir -p "${'$'}UBUNTU_PATH/storage/emulated" 2>/dev/null
          mkdir -p "${'$'}UBUNTU_PATH$operitUserDataMountPath" 2>/dev/null
          mkdir -p "${'$'}UBUNTU_PATH$operitLegacyDataMountPath" 2>/dev/null
          mkdir -p "${'$'}UBUNTU_PATH/data/local/tmp" 2>/dev/null
          mkdir -p "${'$'}UBUNTU_PATH$homeDir" 2>/dev/null

          if [ "${'$'}USE_CHROOT" = "1" ]; then
            # chroot runs outside PRoot: its network could not be sent through Orbit Proxy.
            if [ -n "${'$'}OPERIT_NET_GUARD" ]; then
              echo "${'$'}OPERIT_NET_GUARD_REFUSED" >&2
              return 1
            fi
            CMD_FILE="${'$'}TMPDIR/command_to_exec"
            printf "%s" "${'$'}COMMAND_TO_EXEC" > "${'$'}CMD_FILE" 2>/dev/null || true
            CHROOT_WRAPPER="${'$'}TMPDIR/operit_chroot_wrapper.sh"
            cat > "${'$'}CHROOT_WRAPPER" <<'EOF'
        BIN="$1"
        UBUNTU_PATH="$2"
        CMD_FILE="$3"
        HOME_DIR="$4"
        OPERIT_UID="$5"
        OPERIT_GID="$6"
        OPERIT_GROUPS="$7"
        AUTOMATION_ENV=""
        if [ "$8" = "1" ]; then
          AUTOMATION_ENV="PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0"
        fi
        EXTRA_ENV="$9"
        cleanup_mounts(){
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/dev/pts" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/dev" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/sys" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/proc" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH${'$'}HOME_DIR" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH$currentUserDataRootPath" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/data/data" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/data/local/tmp" 2>/dev/null || true
          "${'$'}BIN/busybox" umount "${'$'}UBUNTU_PATH/sdcard" 2>/dev/null || true
        }
        cleanup_mounts

        "${'$'}BIN/busybox" mkdir -p "${'$'}UBUNTU_PATH/proc" "${'$'}UBUNTU_PATH/sys" "${'$'}UBUNTU_PATH/dev" "${'$'}UBUNTU_PATH/dev/pts" "${'$'}UBUNTU_PATH/sdcard" "${'$'}UBUNTU_PATH$currentUserDataRootPath" "${'$'}UBUNTU_PATH/data/data" "${'$'}UBUNTU_PATH/data/local/tmp" "${'$'}UBUNTU_PATH${'$'}HOME_DIR" 2>/dev/null
        "${'$'}BIN/busybox" mount -t proc proc "${'$'}UBUNTU_PATH/proc" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind /dev "${'$'}UBUNTU_PATH/dev" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind /sys "${'$'}UBUNTU_PATH/sys" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind /dev/pts "${'$'}UBUNTU_PATH/dev/pts" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind $currentEmulatedStoragePath "${'$'}UBUNTU_PATH/sdcard" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind $currentUserDataRootPath "${'$'}UBUNTU_PATH$currentUserDataRootPath" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind /data/data "${'$'}UBUNTU_PATH/data/data" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind /data/local/tmp "${'$'}UBUNTU_PATH/data/local/tmp" 2>/dev/null || true
        "${'$'}BIN/busybox" mount --bind "${'$'}HOME_DIR" "${'$'}UBUNTU_PATH${'$'}HOME_DIR" 2>/dev/null || true
        COMMAND_TO_EXEC="$(cat "${'$'}CMD_FILE" 2>/dev/null)"
        "${'$'}BIN/busybox" chroot "${'$'}UBUNTU_PATH" /usr/bin/env -i ${'$'}AUTOMATION_ENV ${'$'}EXTRA_ENV HOME=/root TERM=xterm-256color LANG=en_US.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin "COMMAND_TO_EXEC=${'$'}COMMAND_TO_EXEC" "OPERIT_UID=${'$'}OPERIT_UID" "OPERIT_GID=${'$'}OPERIT_GID" "OPERIT_GROUPS=${'$'}OPERIT_GROUPS" /bin/bash -lc 'echo LOGIN_SUCCESSFUL; echo TERMINAL_READY; umask 0002; if [ -n "${'$'}OPERIT_GID" ]; then chown 0:"${'$'}OPERIT_GID" /root 2>/dev/null || true; chmod 2775 /root 2>/dev/null || true; fi; eval "${'$'}COMMAND_TO_EXEC"'
        ret=${'$'}?
        cleanup_mounts
        exit ${'$'}ret
        EOF
            chmod 700 "${'$'}CHROOT_WRAPPER" 2>/dev/null || true
            exec su -c "sh \"${'$'}CHROOT_WRAPPER\" \"${'$'}BIN\" \"${'$'}UBUNTU_PATH\" \"${'$'}CMD_FILE\" \"${homeDir}\" \"${'$'}OPERIT_UID\" \"${'$'}OPERIT_GID\" \"${'$'}OPERIT_GROUPS\" \"${'$'}OPERIT_AUTOMATION\" \"${'$'}OPERIT_EXTRA_ENV\""
          fi
          if ! resolve_proot_runtime; then
            return 1
          fi
$prootBindSetup
          if [ "${'$'}USE_CHROOT" != "1" ]; then
            if [ ! -e /proc/stat ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.stat" "/proc/stat"; fi
            if [ ! -e /proc/loadavg ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.loadavg" "/proc/loadavg"; fi
            if [ ! -e /proc/uptime ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.uptime" "/proc/uptime"; fi
            if [ ! -e /proc/version ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.version" "/proc/version"; fi
            if [ ! -e /proc/vmstat ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.vmstat" "/proc/vmstat"; fi
            if [ ! -e /proc/sys/kernel/cap_last_cap ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.sysctl_entry_cap_last_cap" "/proc/sys/kernel/cap_last_cap"; fi
            if [ ! -e /proc/sys/fs/inotify/max_user_watches ]; then probe_and_append_bind_arg "${'$'}UBUNTU_PATH/proc/.sysctl_inotify_max_user_watches" "/proc/sys/fs/inotify/max_user_watches"; fi
          fi
          if [ -n "${'$'}PROOT_BIND_ARGS" ]; then
            set -- ${'$'}PROOT_BIND_ARGS
          else
            set --
          fi
          if [ "${'$'}PROOT_LINK2SYMLINK" = "1" ]; then
            AUTOMATION_ENV=""
            if [ "${'$'}OPERIT_AUTOMATION" = "1" ]; then AUTOMATION_ENV="PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0"; fi
            exec_proot_binary \
              -0 \
              -r "${'$'}UBUNTU_PATH" \
              --link2symlink \
              "${'$'}@" \
              -w /root \
              /usr/bin/env -i \
                ${'$'}AUTOMATION_ENV \
                ${'$'}OPERIT_EXTRA_ENV \
                HOME=/root \
                TERM=xterm-256color \
                LANG=en_US.UTF-8 \
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
                COMMAND_TO_EXEC="${'$'}COMMAND_TO_EXEC" \
                /bin/bash -lc 'echo LOGIN_SUCCESSFUL; echo TERMINAL_READY; eval "${'$'}COMMAND_TO_EXEC"'
          else
            AUTOMATION_ENV=""
            if [ "${'$'}OPERIT_AUTOMATION" = "1" ]; then AUTOMATION_ENV="PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0"; fi
            exec_proot_binary \
              -0 \
              -r "${'$'}UBUNTU_PATH" \
              "${'$'}@" \
              -w /root \
              /usr/bin/env -i \
                ${'$'}AUTOMATION_ENV \
                ${'$'}OPERIT_EXTRA_ENV \
                HOME=/root \
                TERM=xterm-256color \
                LANG=en_US.UTF-8 \
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
                COMMAND_TO_EXEC="${'$'}COMMAND_TO_EXEC" \
                /bin/bash -lc 'echo LOGIN_SUCCESSFUL; echo TERMINAL_READY; eval "${'$'}COMMAND_TO_EXEC"'
          fi
        }
        """.trimIndent()

        val sshShell = """
        ssh_shell(){
          set -x
          install_ubuntu
          configure_sources
          fix_permissions
          sleep 1
          bump_progress
          
          # 先进入Ubuntu环境，然后连接SSH
          # 当SSH退出时，用户会回到本地Ubuntu shell
          login_ubuntu 'echo "Connecting to SSH..."; '"${'$'}SSH_COMMAND"'; echo "SSH connection closed. You are now in local Ubuntu terminal."; /bin/bash -il'
        }
        """.trimIndent()

        return """
        $common
        $installUbuntu
        $configureSources
        $fixPermissions
        $loginUbuntu
        $sshShell
        clear_lines
        start_shell(){
          install_ubuntu
          configure_sources
          fix_permissions
          sleep 1
          bump_progress
          login_ubuntu
        }
        """.trimIndent()
    }

    fun closeTerminalSession(sessionId: String, localPty: Pty? = null) {
        val pty = localPty ?: localPtys[sessionId]
        if (pty == null) {
            if (!groupCloseJobs.containsKey(sessionId)) closeTerminalProcess(sessionId)
            return
        }
        closingSessions.add(sessionId)
        val job = coroutineScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val retired = pty.terminateSession(2_000L)
                logLifecycle("session=$sessionId processCleanup=$retired")
            } finally {
                runCatching { pty.destroy() }
                closeTerminalProcess(sessionId)
                localPtys.remove(sessionId, pty)
                closingSessions.remove(sessionId)
            }
        }
        if (groupCloseJobs.putIfAbsent(sessionId, job) == null) {
            job.invokeOnCompletion { groupCloseJobs.remove(sessionId, job) }
            job.start()
        } else job.cancel()
    }

    private fun closeTerminalProcess(sessionId: String) {
        sessionManager.getSession(sessionId)?.exitJob?.cancel()
        synchronized(inputQueues) { inputQueues.remove(sessionId) }?.close()
        logLifecycle("session=$sessionId closing")
        if (sessionStartups.containsKey(sessionId)) closingSessions.add(sessionId)
        sessionProcesses[sessionId]?.let { process ->
            destroyAndReapSessionProcess(sessionId, process)
        }
        // Delegate to provider to ensure underlying process is killed
        coroutineScope.launch {
            try {
                sessionProviders.remove(sessionId)?.closeSession(sessionId)
                    ?: terminalProvider?.closeSession(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "Error closing session via provider", e)
            }
        }

        activeSessions[sessionId]?.let { session ->
            session.process.destroy()
            activeSessions.remove(sessionId)
            Log.d(TAG, "Closed and removed session: $sessionId")
        }
    }

    private fun writeStartScriptAtomically() {
        val chroot = prefs.getBoolean("chroot_enabled", false)
        val contents = generateStartScript(chroot).replace("\r\n", "\n").replace("\r", "\n")
        val target = File(filesDir, "common.sh")
        val staged = File.createTempFile("common.sh.", ".pending", filesDir)
        try {
            staged.outputStream().use { output ->
                output.write(contents.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            // Same-directory POSIX rename is atomic for readers that source common.sh directly.
            Os.rename(staged.absolutePath, target.absolutePath)
            scriptChroot = chroot
        } finally {
            staged.delete()
        }
    }

    private fun destroyAndReapSessionProcess(sessionId: String, process: Process) {
        process.destroy()
        lateinit var reapJob: kotlinx.coroutines.Job
        reapJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (process.isAlive) delay(25L)
                sessionProcesses.remove(sessionId, process)
            } finally {
                processReapJobs.remove(sessionId, reapJob)
            }
        }
        if (processReapJobs.putIfAbsent(sessionId, reapJob) == null) reapJob.start()
        else reapJob.cancel()
    }

    private fun handleRegularCommand(command: String, session: com.ai.assistance.operit.terminal.data.TerminalSessionData, commandId: String) {
        session.currentCommandOutput.clear()
        session.currentOutputLineCount = 0

        val newCommandItem = CommandHistoryItem(
            id = commandId,
            prompt = session.currentDirectory,
            command = command,
            output = "",
            isExecuting = true
        )

        // Set the current executing command reference for efficient access
        session.currentExecutingCommand = newCommandItem

        // 发出命令开始执行事件
        queueCommandEvent(CommandExecutionEvent(
            commandId = newCommandItem.id,
            sessionId = session.id,
            outputChunk = "",
            isCompleted = false
        ))
    }

    fun prepareForMaintenance() {
        isEnvInitialized = false
        // 释放 provider 连接
        kotlinx.coroutines.runBlocking {
            terminalProvider?.disconnect()
            Log.d(TAG, "Disconnected terminal provider")
            if (localTerminalProvider !== terminalProvider) {
                localTerminalProvider?.disconnect()
            }
            
            // 停止SSHD服务器
            sshdServerManager.stopServer()
            Log.d(TAG, "Stopped SSHD server")
        }
        terminalProvider = null
        localTerminalProvider = null
        sessionProviders.clear()
        
        activeSessions.keys.toList().forEach { sessionId ->
            closeTerminalSession(sessionId)
        }
        sessionManager.cleanup()
        kotlinx.coroutines.runBlocking {
            groupCloseJobs.values.toList().forEach { it.join() }
        }
        Log.d(TAG, "Prepared terminal manager for maintenance.")
    }

    /** Prevent resource preparation and destructive reset from interleaving. */
    suspend fun <T> withEnvironmentMaintenance(block: suspend () -> T): T {
        envInitMutex.lock()
        try {
            prepareForMaintenance()
            return block()
        } finally {
            isEnvInitialized = false
            envInitMutex.unlock()
        }
    }

    fun cleanup() {
        prepareForMaintenance()
        coroutineScope.cancel()
        Log.d(TAG, "All active sessions cleaned up.")
    }

    suspend fun executeHiddenCommand(
        command: String,
        executorKey: String = "default",
        timeoutMs: Long = 120000L,
        /** Run in this phone's Ubuntu even when the terminal is set to SSH. */
        local: Boolean = false,
        /** Keep the command and its output out of the log. */
        quiet: Boolean = false
    ): HiddenExecResult {
        val initialized = initializeEnvironment()
        if (!initialized) {
            return HiddenExecResult(
                output = "",
                exitCode = -1,
                state = HiddenExecResult.State.SHELL_START_FAILED,
                error = "Terminal environment initialization failed"
            )
        }

        val provider = if (local) getTerminalProvider(TerminalType.LOCAL) else getTerminalProvider()
        return provider.executeHiddenCommand(
            command = command,
            executorKey = executorKey,
            timeoutMs = timeoutMs,
            quiet = quiet
        )
    }

    /**
     * 获取文件系统提供者
     * 
     * 根据配置返回对应的提供者（本地或SSH）
     * 如果配置了SSH且已连接，返回SSH的文件系统提供者（共享SFTP连接）
     * 否则返回本地文件系统提供者
     */
    fun getFileSystemProvider(): FileSystemProvider = kotlinx.coroutines.runBlocking {
        getTerminalProvider().getFileSystemProvider()
    }
    
    /**
     * 获取SSHD服务器管理器
     * 
     * 用于管理本地SSHD服务器（反向SSH隧道场景）
     */
    fun getSSHDServerManager(): SSHDServerManager = sshdServerManager
}
