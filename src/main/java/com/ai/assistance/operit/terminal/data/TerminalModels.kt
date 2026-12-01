package com.ai.assistance.operit.terminal.data

import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.terminal.view.domain.ansi.AnsiTerminalEmulator
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * 队列中的命令项
 */
data class QueuedCommand(
    val id: String,
    val command: String
)

/** Shared by session copies; all command transitions use this monitor. */
class CommandLifecycle {
    @Volatile var closed = false
    var cancellingCommandId: String? = null
    /** Commands sent to the session so far (run or queued). */
    var commandsSent = 0
    /** The id of the first command sent to the session. */
    var firstCommandId: String? = null
    /** Someone opened, typed into or interrupted the session: it is never closed for being idle. */
    var attached = false
    /** The session may have started in chroot mode, through su: its root processes are not all visible. */
    @Volatile var mayRunAsRoot = false

    /** Counts command [id] as sent; call under this lifecycle's lock. */
    fun noteCommandSent(id: String) {
        if (commandsSent++ == 0) firstCommandId = id
    }
    val cancellationMutex = kotlinx.coroutines.sync.Mutex()
    val protocol = com.ai.assistance.operit.terminal.CommandProtocol()
    val outputFramer = com.ai.assistance.operit.terminal.TerminalOutputFramer()
    var latestScreen: String? = null
    /** [latestScreen] shows a full-screen program's display. */
    var latestScreenFullscreen = false
}

/**
 * 命令历史项数据类
 */
class CommandHistoryItem(
    val id: String,
    prompt: String,
    command: String,
    output: String,
    isExecuting: Boolean = false
) {
    private var _prompt by mutableStateOf(prompt)
    private var _command by mutableStateOf(command)
    private var _output by mutableStateOf(output)
    private var _isExecuting by mutableStateOf(isExecuting)
    
    val completedOutput = BoundedTerminalOutput()
    private var completedPage = false
    internal var currentLineOmitted = 0L
    internal var currentLineHeadLength = 0
    private data class Gap(val offset: Int, val count: Long)
    private var pageGaps: MutableList<Gap>? = null
    internal val hasPageGap: Boolean get() = !pageGaps.isNullOrEmpty()

    internal fun appendCurrentLine(page: StringBuilder, text: String, replaceLastLine: Boolean = false) {
        if (replaceLastLine) {
            val start = page.lastIndexOf('\n') + 1
            page.setLength(start)
            pageGaps?.removeAll { it.offset >= start }
        }
        if (currentLineOmitted > 0 && currentLineHeadLength <= text.length) {
            val gaps = pageGaps ?: mutableListOf<Gap>().also { pageGaps = it }
            gaps.add(Gap(page.length + currentLineHeadLength, currentLineOmitted))
        }
        page.append(text)
    }

    fun appendOutputPage(text: CharSequence) {
        if (completedPage) completedOutput.append("\n")
        var start = 0
        pageGaps?.forEach { gap ->
            completedOutput.append(text, start, gap.offset)
            completedOutput.appendGap(gap.count)
            start = gap.offset
        }
        completedOutput.append(text, start)
        pageGaps = null
        completedPage = true
    }
    
    // 为AIDL序列化提供稳定的getter
    val prompt: String get() = _prompt
    val command: String get() = _command
    val output: String get() = _output
    val isExecuting: Boolean get() = _isExecuting
    
    // 为UI更新提供setter方法
    fun setPrompt(value: String) { _prompt = value }
    fun setCommand(value: String) { _command = value }
    fun setOutput(value: String) { _output = value }
    fun setExecuting(value: Boolean) { _isExecuting = value }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as CommandHistoryItem
        return id == other.id
    }

    override fun hashCode(): Int {
        return id.hashCode()
    }

    override fun toString(): String {
        return "CommandHistoryItem(id='$id', prompt='$prompt', command='$command', output='${output.take(20)}...', isExecuting=$isExecuting)"
    }
}

/**
 * 会话初始化状态枚举
 */
enum class SessionInitState {
    INITIALIZING,
    LOGGED_IN,
    AWAITING_FIRST_PROMPT,
    READY
}

/**
 * 终端会话数据类
 */
data class TerminalSessionData(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val terminalType: TerminalType = TerminalType.LOCAL,
    val automation: Boolean = false,
    val terminalSession: com.ai.assistance.operit.terminal.TerminalSession? = null,
    val pty: com.ai.assistance.operit.terminal.Pty? = null, // PTY 对象，用于获取终端模式
    val sessionWriter: OutputStreamWriter? = null,
    val currentDirectory: String = "$ ",
    @Transient val currentCommandOutput: StringBuilder = StringBuilder(),
    @Transient val rawBuffer: BoundedTerminalOutput = BoundedTerminalOutput(),
    val isWaitingForInteractiveInput: Boolean = false,
    val lastInteractivePrompt: String = "",
    val isInteractiveMode: Boolean = false,
    val interactivePrompt: String = "",
    val initState: SessionInitState = SessionInitState.INITIALIZING,
    val readJob: Job? = null,
    val exitJob: Job? = null,
    val isFullscreen: Boolean = false,
    @Transient val ansiParser: AnsiTerminalEmulator = AnsiTerminalEmulator(),
    @Transient var currentExecutingCommand: CommandHistoryItem? = null,
    @Transient var currentOutputLineCount: Int = 0,
    @Transient val commandQueue: MutableList<QueuedCommand> = mutableListOf(),
    @Transient val commandLifecycle: CommandLifecycle = CommandLifecycle(),
    // 保存每个会话的滚动位置
    var scrollOffsetY: Float = 0f
) {
    val isInitializing: Boolean
        get() = initState != SessionInitState.READY
}

/**
 * 终端状态数据类
 */
data class TerminalState(
    val sessions: List<TerminalSessionData> = emptyList(),
    val currentSessionId: String? = null,
    val isLoading: Boolean = false,
    val error: String? = null
) {
    val currentSession: TerminalSessionData?
        get() = currentSessionId?.let { sessionId ->
            sessions.find { it.id == sessionId }
        }
}

/**
 * 包管理器类型
 */
enum class PackageManagerType(val displayName: String) {
    APT("APT"),
    PIP("Pip/Uv"),
    NPM("NPM"),
    RUST("Rust/Cargo")
}

/**
 * 镜像源信息
 */
@Serializable
data class MirrorSource(
    val id: String,
    val name: String,
    val url: String,
    val isHttps: Boolean = false
)

/**
 * 源配置
 */
data class SourceConfig(
    val packageManager: PackageManagerType,
    val selectedSourceId: String,
    val sources: List<MirrorSource>
)
