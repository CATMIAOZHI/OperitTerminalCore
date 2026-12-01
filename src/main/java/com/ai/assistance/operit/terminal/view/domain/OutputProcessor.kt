package com.ai.assistance.operit.terminal.view.domain

import android.util.Log
import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.terminal.SessionDirectoryEvent
import com.ai.assistance.operit.terminal.SessionManager
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.data.TerminalSessionData
import com.ai.assistance.operit.terminal.view.domain.ansi.AnsiUtils

/**
 * 终端输出的会话处理状态
 * @property justHandledCarriageReturn 如果最近处理的行分隔符是回车符（CR），则为 true
 */
private data class SessionProcessingState(
    var justHandledCarriageReturn: Boolean = false
)

/**
 * 终端输出处理器
 * 负责处理和解析终端输出，更新会话状态
 */
class OutputProcessor(
    private val onCommandExecutionEvent: (CommandExecutionEvent) -> Unit = {},
    private val onDirectoryChangeEvent: (SessionDirectoryEvent) -> Unit = {},
    private val onCommandCompleted: (String) -> Unit = {}
) {

    private val sessionStates = mutableMapOf<String, SessionProcessingState>()

    companion object {
        private const val TAG = "OutputProcessor"
        private const val MAX_LINES_PER_HISTORY_ITEM = 10

        private const val MAX_RAW_BUFFER_CHARS = 256 * 1024
        private const val MAX_OUTPUT_PAGES_PER_COMMAND = 100
    }

    /**
     * 处理终端输出
     */
    fun processOutput(
        sessionId: String,
        chunk: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        var dynamic = session.isFullscreen
        session.commandLifecycle.outputFramer.feed(chunk) { frame ->
            val current = sessionManager.getSession(sessionId) ?: return@feed
            val protocol = current.commandLifecycle.protocol
            val start = com.ai.assistance.operit.terminal.COMMAND_START_FRAME.matchEntire(frame)
            if (start != null && current.automation) {
                if (start.groupValues[1] == protocol.activeToken && !protocol.started) {
                    protocol.started = true
                    // Whatever is still buffered is the tail of the echoed input line.
                    current.rawBuffer.clear()
                }
                return@feed
            }
            val result = Regex("\u001b]633;Operit;([a-f0-9]+);([0-9]{1,3})(?:\u0007|\u001b\\\\)")
                .matchEntire(frame)
            if (result != null && current.automation) {
                val token = result.groupValues[1]
                val code = result.groupValues[2].toInt().takeIf { it in 0..255 }
                if (token == protocol.token && protocol.installing) {
                    protocol.ready = true
                } else if (token == protocol.activeToken && code != null) {
                    protocol.started = true
                    publishScreen(sessionId, sessionManager)
                    val tail = AnsiUtils.stripAnsi(current.rawBuffer.toString())
                    current.rawBuffer.clear()
                    if (tail.isNotEmpty()) updateCommandOutput(sessionId, tail, sessionManager)
                    finishCurrentCommand(sessionId, sessionManager, code)
                }
                return@feed
            }
            if (frame == "\u001b[?1049h" || frame == "\u001b[?1049l") {
                if (current.isFullscreen) publishScreen(sessionId, sessionManager)
                else {
                    val tail = AnsiUtils.stripAnsi(current.rawBuffer.toString())
                    if (tail.isNotEmpty()) updateCommandOutput(sessionId, tail, sessionManager)
                }
                current.rawBuffer.clear()
                current.ansiParser.parse(frame)
                sessionManager.updateSession(sessionId) { it.copy(isFullscreen = frame.endsWith("h")) }
                dynamic = true
                // Leaving the alternate screen says nothing about command completion.
            } else if (current.isFullscreen) {
                current.ansiParser.parse(frame)
                dynamic = true
            } else {
                processText(sessionId, frame, sessionManager)
            }
        }
        val current = sessionManager.getSession(sessionId) ?: return
        if (dynamic || current.rawBuffer.isNotEmpty() || chunk.contains('\r')) {
            publishScreen(sessionId, sessionManager)
        }
    }

    private fun publishScreen(sessionId: String, sessionManager: SessionManager) {
        val session = sessionManager.getSession(sessionId) ?: return
        val item = session.currentExecutingCommand ?: return
        val screen = session.ansiParser.getScreenContent().joinToString("\n") { row ->
            row.joinToString("") { it.char.toString() }.trimEnd()
        }.trimEnd().takeLast(12_000)
        val fullscreen = session.isFullscreen
        if (screen == session.commandLifecycle.latestScreen &&
            fullscreen == session.commandLifecycle.latestScreenFullscreen) return
        session.commandLifecycle.latestScreen = screen
        session.commandLifecycle.latestScreenFullscreen = fullscreen
        onCommandExecutionEvent(CommandExecutionEvent(item.id, sessionId, "", false, screen = screen,
            screenFullscreen = fullscreen))
    }

    private fun processText(
        sessionId: String,
        chunk: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        session.rawBuffer.append(chunk)

        if (session.rawBuffer.length > MAX_RAW_BUFFER_CHARS) {
            val over = session.rawBuffer.length - MAX_RAW_BUFFER_CHARS
            session.rawBuffer.delete(0, over)
        }

        Log.d(TAG, "Processing chunk for session $sessionId. New buffer size: ${session.rawBuffer.length}")

        // 始终更新 ANSI 解析器（用于 Canvas 渲染），包括初始化阶段
        // 这样用户可以看到初始化过程中的所有输出，包括错误信息
        session.ansiParser.parse(chunk)
        
        // 如果在全屏模式下，跳过行解析逻辑（全屏应用自己管理屏幕）
        if (session.isFullscreen) {
            // 不需要再次解析，ansiParser 已经更新
            return
        }

        val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }

        // 从缓冲区中提取并处理行
        while (session.rawBuffer.isNotEmpty()) {
            val bufferContent = session.rawBuffer.toString()
            val newlineIndex = bufferContent.indexOf('\n')
            val carriageReturnIndex = bufferContent.indexOf('\r')

            if (carriageReturnIndex != -1 && (newlineIndex == -1 || carriageReturnIndex < newlineIndex)) {
                // We have a carriage return.
                val line = bufferContent.substring(0, carriageReturnIndex)

                val isCRLF = carriageReturnIndex + 1 < bufferContent.length && bufferContent[carriageReturnIndex + 1] == '\n'
                val consumedLength = if (isCRLF) carriageReturnIndex + 2 else carriageReturnIndex + 1

                session.rawBuffer.delete(0, consumedLength)

                if (isCRLF) {
                    // It's a CRLF, treat as a normal line. `processLine` will handle the
                    // case where this CRLF finalizes a progress-updated line.
                    Log.d(TAG, "Processing CRLF line: '$line'")
                    processLine(sessionId, line, sessionManager)
                } else {
                    // It's just CR, treat as a progress update.
                    Log.d(TAG, "Processing CR line: '$line'")
                    handleCarriageReturn(sessionId, line, sessionManager)
                }
            } else if (newlineIndex != -1) {
                // We have a newline without a preceding carriage return.
                val line = bufferContent.substring(0, newlineIndex)
                session.rawBuffer.delete(0, newlineIndex + 1)
                Log.d(TAG, "Processing LF line: '$line'")
                processLine(sessionId, line, sessionManager)
            } else {
                // No full line-terminator found in the buffer.
                
                // 首先检查是否是进度行（优先级最高，避免被误判为提示符）
                if (AnsiUtils.isProgressLine(bufferContent)) {
                    Log.d(TAG, "Detected progress line in buffer: '$bufferContent'")
                    val cleanContent = AnsiUtils.stripAnsi(bufferContent)
                    Log.d(TAG, "Stripped progress line: '$cleanContent'")
                    handleCarriageReturn(sessionId, bufferContent, sessionManager)
                    session.rawBuffer.clear()
                    continue // Re-check buffer in case more data came in
                }
                
                // 然后检查是否是提示符
                val cleanContent = AnsiUtils.stripAnsi(bufferContent)
                
                // 检查是否是普通 shell 提示符
                val isShellPrompt = isPrompt(cleanContent)
                
                // 使用 PTY 模式检测是否在等待输入
                val isWaitingInput = isInteractivePrompt(cleanContent, sessionId, sessionManager)
                
                if (isShellPrompt || isWaitingInput) {
                    Log.d(TAG, "Processing remaining buffer as interactive/shell prompt: '$bufferContent'")
                    // Since this is not a newline-terminated line, the justHandledCarriageReturn
                    // state from a previous CR is not relevant here. We reset it to ensure
                    // the prompt is processed correctly by handleReadyState.
                    state.justHandledCarriageReturn = false
                    
                    // 如果是交互式提示符（非普通 shell 提示符），进入交互模式
                    if (isWaitingInput && !isShellPrompt) {
                        handleInteractivePrompt(sessionId, cleanContent, sessionManager)
                    } else {
                        processLine(sessionId, bufferContent, sessionManager)
                    }
                    session.rawBuffer.clear()
                }
                break // Exit loop, wait for more data.
            }
        }
    }

    /**
     * 清理已关闭会话的处理状态，避免状态表长期增长。
     */
    fun clearSessionState(sessionId: String) {
        sessionStates.remove(sessionId)
    }

    private fun handleCarriageReturn(sessionId: String, line: String, sessionManager: SessionManager) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        val session = sessionManager.getSession(sessionId) ?: return
        if (session.initState != SessionInitState.READY) {
            processLine(sessionId, line, sessionManager)
            return
        }
        
        // 检查是否是命令提示符（优先级最高）
        // 即使是 CR line，如果是提示符也应该作为命令完成处理
        if (isPrompt(cleanLine.trim()) && handlePrompt(sessionId, cleanLine, sessionManager)) {
            Log.d(TAG, "Detected prompt in CR line: '$cleanLine'")
            sessionStates[sessionId]?.justHandledCarriageReturn = false
            return
        }
        
        // 只有在清理后的内容非空时才处理为进度更新
        // 空内容（如 ANSI 控制序列）不应影响下一行的处理
        if (cleanLine.isNotEmpty()) {
            updateProgressOutput(sessionId, cleanLine, sessionManager)
            sessionStates[sessionId]?.justHandledCarriageReturn = true
        }
        // 如果是空内容（纯 ANSI 控制序列），不设置 justHandledCarriageReturn
        // 这样下一行会被正常处理，而不是被当作进度更新
    }

    private fun processLine(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return

        when (session.initState) {
            SessionInitState.INITIALIZING -> {
                handleInitializingState(sessionId, line, sessionManager)
            }
            SessionInitState.LOGGED_IN -> {
                handleLoggedInState(sessionId, line, sessionManager)
            }
            SessionInitState.AWAITING_FIRST_PROMPT -> {
                handleAwaitingFirstPromptState(sessionId, line, sessionManager)
            }
            SessionInitState.READY -> {
                val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }
                if (state.justHandledCarriageReturn) {
                    // A newline is received after a carriage return. This finalizes the line that was being updated.
                    state.justHandledCarriageReturn = false // Reset state immediately

                    val cleanLine = AnsiUtils.stripAnsi(line)

                    if (cleanLine.isNotEmpty()) {
                        updateProgressOutput(sessionId, cleanLine, sessionManager)
                    }

                    // Always append a newline to finalize the line and move to the next.
                    val currentItem = session.currentExecutingCommand
                    if (currentItem != null) {
                        // A finished progress line counts toward the page like any other line:
                        // output made only of such lines otherwise never turned a page and kept
                        // growing for as long as the command ran.
                        val counted = currentItem.isExecuting && !echoing(session) &&
                            session.currentCommandOutput.isNotEmpty()
                        if (counted) session.currentOutputLineCount++
                        if (!(counted && turnPageIfFull(session, currentItem))) {
                            session.currentCommandOutput.append('\n')
                            currentItem.setOutput(session.currentCommandOutput.toString())
                        }
                    }
                } else {
                    handleReadyState(sessionId, line, sessionManager)
                }
            }
        }
    }

    private fun handleInitializingState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        if (line.contains("LOGIN_SUCCESSFUL")) {
            Log.d(TAG, "Login successful marker found.")
            sessionManager.getSession(sessionId)?.let { session ->
                session.currentCommandOutput.clear()
                sessionManager.updateSession(sessionId) {
                    it.copy(initState = SessionInitState.LOGGED_IN)
                }
            }
        }
    }

    private fun handleLoggedInState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        if (AnsiUtils.stripAnsi(line).contains("TERMINAL_READY")) {
            Log.d(TAG, "TERMINAL_READY marker found.")
            sessionManager.updateSession(sessionId) { session ->
                session.copy(initState = SessionInitState.AWAITING_FIRST_PROMPT)
            }
        }
    }

    private fun handleAwaitingFirstPromptState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        Log.d(TAG, "handleAwaitingFirstPromptState: checking line: '$cleanLine'")
        if (handlePrompt(sessionId, cleanLine, sessionManager)) {
            val session = sessionManager.getSession(sessionId) ?: return
            val protocol = session.commandLifecycle.protocol
            if (session.automation && session.terminalType == com.ai.assistance.operit.terminal.provider.type.TerminalType.LOCAL &&
                !protocol.ready) {
                if (!protocol.installing) {
                    protocol.installing = true
                    session.sessionWriter?.apply { write(protocol.bootstrap() + "\n"); flush() }
                }
                return
            }
            Log.d(TAG, "First prompt detected. Session is now ready.")
            sessionManager.updateSession(sessionId) { session ->
                session.copy(initState = SessionInitState.READY)
            }
            
            // 发送欢迎语到 Canvas
            sendWelcomeMessage(sessionId, sessionManager)
        } else {
            Log.d(TAG, "Not a prompt, continuing to wait...")
        }
    }

    private fun handleReadyState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        Log.d(TAG, "Stripped line: '$cleanLine'")

        // 跳过TERMINAL_READY信号
        if (cleanLine.trim() == "TERMINAL_READY") {
            return
        }

        val session = sessionManager.getSession(sessionId) ?: return

        // 检测命令回显
        if (isCommandEcho(cleanLine, session)) {
            Log.d(TAG, "Ignoring command echo: '$cleanLine'")
            return
        }

        // 优先处理常规提示符，因为它表示命令结束
        if (handlePrompt(sessionId, cleanLine, sessionManager)) {
            return
        }

        // 注意：不在这里检测交互式提示符，因为这里处理的是以 CRLF 结束的完整行
        // 真正的交互式提示符通常不以换行结束，会在 buffer 末尾被检测到（第 118 行）

        // 处理普通输出
        updateCommandOutput(sessionId, cleanLine, sessionManager)
    }

    /**
     * 检测是否是提示符
     */
    fun isPrompt(line: String): Boolean {
        val cwdPromptRegex = Regex("<cwd>(.*)</cwd>.*[#$]")
        if (cwdPromptRegex.containsMatchIn(line)) {
            return true
        }

        val trimmed = line.trim()
        return trimmed.endsWith("$") ||
                trimmed.endsWith("#") ||
                trimmed.endsWith("$ ") ||
                trimmed.endsWith("# ") ||
                Regex(".*@[a-zA-Z0-9.\\-]+\\s?:\\s?~?/?.*[#$]\\s*$").matches(trimmed) ||
                Regex("root@[a-zA-Z0-9.\\-]+:\\s?~?/?.*#\\s*$").matches(trimmed)
    }

    /**
     * 处理提示符
     */
    private fun handlePrompt(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ): Boolean {
        val session = sessionManager.getSession(sessionId) ?: return false
        // Automation completion comes from the command token, not arbitrary output ending in #/$.
        if (session.commandLifecycle.protocol.activeToken != null &&
            session.commandLifecycle.cancellingCommandId == null) return false

        val cwdPromptRegex = Regex("<cwd>(.*)</cwd>.*[#$]")
        val match = cwdPromptRegex.find(line)

        val isAPrompt = if (match != null) {
            val path = match.groups[1]?.value?.trim() ?: "~"
            sessionManager.updateSession(sessionId) { session ->
                session.copy(currentDirectory = "$path $")
            }
            
            // 发出目录变化事件
            onDirectoryChangeEvent(SessionDirectoryEvent(
                sessionId = sessionId,
                currentDirectory = "$path $"
            ))
            
            Log.d(TAG, "Matched CWD prompt. Path: $path")

            val outputBeforePrompt = line.substring(0, match.range.first)
            if (outputBeforePrompt.isNotBlank()) {
                session.currentCommandOutput.append(outputBeforePrompt)
            }
            true
        } else {
            val trimmed = line.trim()
            val isFallbackPrompt = trimmed.endsWith("$") ||
                    trimmed.endsWith("#") ||
                    trimmed.endsWith("$ ") ||
                    trimmed.endsWith("# ") ||
                    Regex(".*@[a-zA-Z0-9.\\-]+\\s?:\\s?~?/?.*[#$]\\s*$").matches(trimmed) ||
                    Regex("root@[a-zA-Z0-9.\\-]+:\\s?~?/?.*#\\s*$").matches(trimmed)

            if (isFallbackPrompt) {
                val regex = Regex(""".*:\s*(~?/?.*)\s*[#$]$""")
                val matchResult = regex.find(trimmed)
                val cleanPrompt = matchResult?.groups?.get(1)?.value?.trim() ?: trimmed
                sessionManager.updateSession(sessionId) { session ->
                    session.copy(currentDirectory = "${cleanPrompt} $")
                }
                
                // 发出目录变化事件
                onDirectoryChangeEvent(SessionDirectoryEvent(
                    sessionId = sessionId,
                    currentDirectory = "${cleanPrompt} $"
                ))
                
                Log.d(TAG, "Matched fallback prompt: $cleanPrompt")
                true
            } else {
                false
            }
        }

        if (isAPrompt) {
            // 检测到常规提示符，表示我们回到了shell。
            // 确保退出任何持久的交互模式。
            if (session.isInteractiveMode) {
                sessionManager.updateSession(sessionId) {
                    it.copy(
                        isInteractiveMode = false,
                        interactivePrompt = ""
                    )
                }
            }
            finishCurrentCommand(sessionId, sessionManager)
            return true
        }
        return false
    }

    /**
     * 使用 PTY 模式检测是否正在等待交互式输入
     * 完全依赖 PTY 层面的状态，不使用任何文本模式匹配
     */
    fun isInteractivePrompt(line: String, sessionId: String, sessionManager: SessionManager): Boolean {
        val session = sessionManager.getSession(sessionId) ?: return false
        val pty = session.pty ?: return false
        
        // 只在有命令执行时才检测（避免误判普通 shell 提示符）
        if (session.currentExecutingCommand?.isExecuting != true) {
            return false
        }
        
        try {
            val ptyMode = pty.getPtyMode()
            val isWaiting = ptyMode.isWaitingForInput()
            
            if (!isWaiting) {
                return false
            }
            
            // 无论 canonical 还是 non-canonical mode，都完全依赖 PTY 状态判断
            // 不使用任何文本模式匹配或关键词判断
            val mode = if (ptyMode.isCanonicalMode) "canonical" else "non-canonical"
            Log.d(TAG, "Detected interactive prompt ($mode mode, available=${ptyMode.availableBytes}): $line")
            
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error checking PTY mode", e)
            return false
        }
    }



    private fun handleInteractivePrompt(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        Log.d(TAG, "Detected interactive prompt: $cleanLine")
        val session = sessionManager.getSession(sessionId) ?: return
        // A PS2 "> " while the input is still being echoed is not the command asking for input.
        if (echoing(session)) return
        
        sessionManager.updateSession(sessionId) { session ->
            session.copy(
                isWaitingForInteractiveInput = true,
                lastInteractivePrompt = cleanLine,
                isInteractiveMode = true, // 统一标记为交互模式
                interactivePrompt = cleanLine
            )
        }

        // 将交互式提示添加到当前命令的输出中
        if (cleanLine.isNotBlank()) {
            updateCommandOutput(sessionId, cleanLine, sessionManager)
        }
    }



    private fun isCommandEcho(cleanLine: String, session: TerminalSessionData): Boolean {
        val lastExecutingItem = session.currentExecutingCommand
        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
            val commandToCheck = lastExecutingItem.command.trim()
            val lineToCheck = cleanLine.trim()
            val isMatch = lineToCheck == commandToCheck ||
                lineToCheck == session.commandLifecycle.protocol.envelope

            if (session.currentCommandOutput.isEmpty() && isMatch) {
                return true
            }
        }
        return false
    }

    /** An automation command whose start marker has not arrived: lines now are the echoed input. */
    private fun echoing(session: TerminalSessionData): Boolean {
        val protocol = session.commandLifecycle.protocol
        return session.automation && protocol.activeToken != null && !protocol.started &&
            session.commandLifecycle.cancellingCommandId == null
    }

    private fun updateCommandOutput(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        if (echoing(session)) return
        val currentItem = session.currentExecutingCommand

        if (currentItem != null && currentItem.isExecuting) {
            val builder = session.currentCommandOutput
            // 确保输出之间有换行符
            if (builder.isNotEmpty() && builder.last() != '\n') {
                builder.append('\n')
            }
            builder.append(cleanLine)

            // 实时更新当前输出块
            currentItem.setOutput(builder.toString())
            session.currentOutputLineCount++
            
            // 发出命令执行过程事件
            onCommandExecutionEvent(CommandExecutionEvent(
                commandId = currentItem.id,
                sessionId = sessionId,
                outputChunk = cleanLine,
                isCompleted = false
            ))

            turnPageIfFull(session, currentItem)
        }
    }

    /** 当前页已满时，将其添加到已完成的页面列表并开始新的一页；翻页了返回 true。 */
    private fun turnPageIfFull(
        session: com.ai.assistance.operit.terminal.data.TerminalSessionData,
        currentItem: com.ai.assistance.operit.terminal.data.CommandHistoryItem,
    ): Boolean {
        if (session.currentOutputLineCount < MAX_LINES_PER_HISTORY_ITEM) return false
        while (currentItem.outputPages.size >= MAX_OUTPUT_PAGES_PER_COMMAND) {
            currentItem.outputPages.removeAt(0)
        }
        // The page as written: a progress line's output is shown trimmed, the page keeps it whole.
        // The same length means the shown output is already that text (no copy is made then).
        val builder = session.currentCommandOutput
        currentItem.outputPages.add(currentItem.output.takeIf { it.length == builder.length } ?: builder.toString())
        session.currentCommandOutput.clear()
        session.currentOutputLineCount = 0
        currentItem.setOutput("") // 为新页面清空实时输出
        return true
    }

    private fun updateProgressOutput(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        if (echoing(session)) return
        val builder = session.currentCommandOutput
        val lastExecutingItem = session.currentExecutingCommand

        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
             // More efficient way to replace the last line
            val lastNewlineIndex = builder.lastIndexOf('\n')
            if (lastNewlineIndex != -1) {
                // Found a newline, replace everything after it
                builder.setLength(lastNewlineIndex + 1)
                builder.append(cleanLine)
            } else {
                // No newline, replace the whole buffer
                builder.clear()
                builder.append(cleanLine)
            }
            // Update history from the builder
            lastExecutingItem.setOutput(builder.toString().trimEnd())
        }
    }

    private fun finishCurrentCommand(sessionId: String, sessionManager: SessionManager, exitCode: Int? = null) {
        sessionManager.updateSession(sessionId) { session ->
            session.copy(
                isWaitingForInteractiveInput = false,
                lastInteractivePrompt = "",
                isInteractiveMode = false,
                interactivePrompt = ""
            )
        }

        val session = sessionManager.getSession(sessionId) ?: return
        val lastExecutingItem = session.currentExecutingCommand

        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
            val finalOutput = buildString {
                if (lastExecutingItem.outputPages.isNotEmpty()) {
                    append(lastExecutingItem.outputPages.joinToString("\n"))
                }
                // Trimmed only as a whole below: a page break must not cut a line's own spaces.
                val tail = session.currentCommandOutput.toString()
                if (tail.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(tail)
                }
            }.trim()

            lastExecutingItem.setOutput(finalOutput)
            lastExecutingItem.setExecuting(false)

            Log.i(TAG, "Finishing command ${lastExecutingItem.id} for session $sessionId")
            
            // 发出命令完成事件
            onCommandExecutionEvent(CommandExecutionEvent(
                commandId = lastExecutingItem.id,
                sessionId = sessionId,
                outputChunk = finalOutput,
                isCompleted = true,
                terminationReason = if (session.commandLifecycle.cancellingCommandId == lastExecutingItem.id) "cancelled" else null,
                exitCode = exitCode,
                screen = session.commandLifecycle.latestScreen,
                screenFullscreen = session.commandLifecycle.latestScreenFullscreen
            ))

            // Clear the reference since command is no longer executing
            session.currentExecutingCommand = null
            session.currentCommandOutput.clear()
            session.commandLifecycle.protocol.activeToken = null
            session.commandLifecycle.protocol.envelope = null
            
            // 通知命令已完成，可以处理下一个队列命令
            onCommandCompleted(sessionId)
        }
    }

    fun handleSessionExit(
        sessionId: String,
        message: String,
        sessionManager: SessionManager,
        sessionExitCode: Int? = null
    ) {
        sessionManager.updateSession(sessionId) {
            it.copy(
                isWaitingForInteractiveInput = false,
                lastInteractivePrompt = "",
                isInteractiveMode = false,
                interactivePrompt = ""
            )
        }

        val session = sessionManager.getSession(sessionId) ?: return
        finishClosedSession(session, message, sessionExitCode)
    }

    /** Caller owns the shared command monitor, including after removal from SessionManager. */
    fun finishClosedSession(session: TerminalSessionData, message: String, sessionExitCode: Int? = null) {
        if (session.commandLifecycle.closed) return
        session.commandLifecycle.closed = true
        val sessionId = session.id
        val remainingOutput = AnsiUtils.stripAnsi(session.rawBuffer.toString())
        session.rawBuffer.clear()
        session.ansiParser.parse("\r\n$message\r\n")

        val lastExecutingItem = session.currentExecutingCommand
        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
            val builder = session.currentCommandOutput
            builder.append(remainingOutput)
            if (builder.isNotEmpty() && builder.last() != '\n') {
                builder.append('\n')
            }
            builder.append(message)

            val finalOutput = buildString {
                if (lastExecutingItem.outputPages.isNotEmpty()) {
                    append(lastExecutingItem.outputPages.joinToString("\n"))
                }
                val tail = builder.toString()
                if (tail.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(tail)
                }
            }.trim()

            lastExecutingItem.setOutput(finalOutput)
            lastExecutingItem.setExecuting(false)

            onCommandExecutionEvent(
                CommandExecutionEvent(
                    commandId = lastExecutingItem.id,
                    sessionId = sessionId,
                    outputChunk = finalOutput,
                    isCompleted = true,
                    terminationReason = "session_closed",
                    sessionExitCode = sessionExitCode,
                    screen = session.commandLifecycle.latestScreen,
                    screenFullscreen = session.commandLifecycle.latestScreenFullscreen
                )
            )

            session.currentExecutingCommand = null
        }

        session.currentCommandOutput.clear()
        session.currentOutputLineCount = 0
        session.commandQueue.forEach {
            onCommandExecutionEvent(CommandExecutionEvent(
                commandId = it.id,
                sessionId = sessionId,
                outputChunk = "",
                isCompleted = true,
                terminationReason = "session_closed"
            ))
        }
        session.commandQueue.clear()
    }

    /**
     * 发送欢迎消息到 Canvas
     * 在 READY 状态时清屏，然后显示欢迎消息
     */
    private fun sendWelcomeMessage(sessionId: String, sessionManager: SessionManager) {
        val session = sessionManager.getSession(sessionId) ?: return
        
        // 构建欢迎消息，包含 ANSI 控制序列
        // \u001B[2J - 清屏（清除初始化过程中的所有输出）
        // \u001B[H - 移动光标到左上角
        // 使用 \r\n 确保正确换行（\r 回车到行首，\n 换到下一行）
        val welcomeMessage = "\u001B[2J\u001B[H" +
            "  ___                   _ _   \r\n" +
            " / _ \\ _ __   ___ _ __ (_) |_ \r\n" +
            "| | | | '_ \\ / _ \\ '__ | | __|\r\n" +
            "| |_| | |_) |  __/ |   | | |_ \r\n" +
            " \\___/| .__/ \\___|_|   |_|\\__|\r\n" +
            "      |_|                    \r\n" +
            "\r\n" +
            "  >> Your portable Ubuntu environment on Android <<\r\n" +
            "\r\n"
        
        // 直接发送到 ANSI 解析器（Canvas 渲染）
        // 清屏操作会清除之前初始化过程中的所有输出
        session.ansiParser.parse(welcomeMessage)
        
        Log.d(TAG, "Screen cleared and welcome message sent to Canvas for session $sessionId")
    }

}
