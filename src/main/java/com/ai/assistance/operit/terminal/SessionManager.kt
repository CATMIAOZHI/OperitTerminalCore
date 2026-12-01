package com.ai.assistance.operit.terminal

import android.util.Log
import com.ai.assistance.operit.terminal.data.TerminalSessionData
import com.ai.assistance.operit.terminal.data.TerminalState
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 终端会话管理器
 * 负责管理多个终端会话的生命周期
 */
class SessionManager(private val terminalManager: TerminalManager) {
    
    private val _state = MutableStateFlow(TerminalState())
    val state: StateFlow<TerminalState> = _state.asStateFlow()
    
    /**
     * 创建新会话
     * 
     * @param title 会话标题
     * @param terminalType 终端类型
     */
    fun createNewSession(
        title: String? = null,
        terminalType: TerminalType,
        makeCurrent: Boolean = true,
        automation: Boolean = false
    ): TerminalSessionData {
        lateinit var newSession: TerminalSessionData
        _state.update { currentState ->
            val sessionCount = currentState.sessions.size + 1
            val defaultTitle = when (terminalType) {
                TerminalType.LOCAL -> "Ubuntu $sessionCount"
                TerminalType.SSH -> "SSH $sessionCount"
                else -> "Terminal $sessionCount"
            }
            newSession = TerminalSessionData(
                title = title ?: defaultTitle,
                terminalType = terminalType,
                automation = automation
            )
            currentState.copy(
                sessions = currentState.sessions + newSession,
                currentSessionId = if (makeCurrent) newSession.id else currentState.currentSessionId
            )
        }
        
        Log.d("SessionManager", "Created new session: ${newSession.id} (type: $terminalType)")
        return newSession
    }
    
    /**
     * 切换到指定会话
     */
    fun switchToSession(sessionId: String): Boolean {
        var switched = false
        _state.update { currentState ->
            if (currentState.sessions.any { it.id == sessionId }) {
                switched = true
                currentState.copy(currentSessionId = sessionId)
            } else {
                currentState
            }
        }
        if (switched) {
            Log.d("SessionManager", "Switched to session: $sessionId")
        } else {
            Log.w("SessionManager", "Session not found: $sessionId")
        }
        return switched
    }
    
    /**
     * 关闭会话
     */
    /**
     * Closes [sessionId]; with [onlyIf], only when it holds, checked under the session's command
     * lock, and only while the session is not the one shown (not even picked when another closed).
     */
    fun closeSession(sessionId: String, onlyIf: ((TerminalSessionData) -> Boolean)? = null): Boolean {
        val existing = getSession(sessionId) ?: return false
        val sessionToClose = synchronized(existing.commandLifecycle) {
            if (onlyIf != null) {
                val current = getSession(sessionId) ?: return false
                if (current.commandLifecycle.closed || !onlyIf(current)) return false
            }
            val session = takeSession(sessionId, requireNotCurrent = onlyIf != null) ?: return false
            terminalManager.finishClosedSession(session)
            session
        }
        try {
            sessionToClose.exitJob?.cancel()
            sessionToClose.readJob?.cancel()
        } catch (e: Exception) {
            Log.e("SessionManager", "Error cleaning up session streams", e)
        } finally {
            // The process goes first: a write stuck in a full PTY holds the writer until it does.
            terminalManager.closeTerminalSession(sessionId, sessionToClose.pty.takeIf {
                sessionToClose.terminalType == TerminalType.LOCAL
            })
            sessionToClose.sessionWriter?.let { writer ->
                Thread({
                    runCatching { writer.close() }
                        .onFailure { Log.e("SessionManager", "Error closing session input", it) }
                }, "terminal-close-$sessionId").apply { isDaemon = true }.start()
            }
        }

        terminalManager.onSessionClosed(sessionId)
        Log.d("SessionManager", "Closed session: $sessionId")
        return true
    }

    /** The final command events have already been published. Keep the user's scrollback usable. */
    internal fun releaseExitedSession(sessionId: String) {
        val session = getSession(sessionId) ?: return
        synchronized(session.commandLifecycle) {
            if (!session.commandLifecycle.closed) return
            if (session.automation && !session.commandLifecycle.attached &&
                takeSession(sessionId, requireNotCurrent = true) != null) return
            updateSession(sessionId) {
                it.commandLifecycle.latestScreen = null
                it.commandLifecycle.protocol.envelope = null
                it.copy(terminalSession = null, pty = null, sessionWriter = null, readJob = null,
                    exitJob = null, currentCommandOutput = StringBuilder(), rawBuffer = BoundedTerminalOutput())
            }
        }
    }

    /** Atomically claim a visible session for closing so concurrent close callers are ordered. */
    private fun takeSession(sessionId: String, requireNotCurrent: Boolean = false): TerminalSessionData? {
        while (true) {
            val currentState = _state.value
            val sessionToClose = currentState.sessions.find { it.id == sessionId } ?: return null
            if (requireNotCurrent && currentState.currentSessionId == sessionId) return null
            val updatedSessions = currentState.sessions.filter { it.id != sessionId }
            val newCurrentSessionId = if (currentState.currentSessionId == sessionId) {
                updatedSessions.firstOrNull()?.id
            } else {
                currentState.currentSessionId
            }
            
            val updatedState = currentState.copy(
                sessions = updatedSessions,
                currentSessionId = newCurrentSessionId
            )
            if (_state.compareAndSet(currentState, updatedState)) return sessionToClose
        }
    }
    
    /**
     * 更新会话数据
     */
    fun updateSession(sessionId: String, updater: (TerminalSessionData) -> TerminalSessionData) {
        val existing = getSession(sessionId) ?: return
        synchronized(existing.commandLifecycle) {
            _state.update { currentState ->
                val updatedSessions = currentState.sessions.map { session ->
                    if (session.id == sessionId) {
                        updater(session)
                    } else {
                        session
                    }
                }
                currentState.copy(sessions = updatedSessions)
            }
        }
    }
    
    /**
     * 保存会话的滚动位置
     */
    fun saveScrollOffset(sessionId: String, scrollOffset: Float) {
        updateSession(sessionId) { session ->
            session.copy(scrollOffsetY = scrollOffset)
        }
    }
    
    /**
     * 获取会话的滚动位置
     */
    fun getScrollOffset(sessionId: String): Float {
        return getSession(sessionId)?.scrollOffsetY ?: 0f
    }
    
    /**
     * 获取当前会话
     */
    fun getCurrentSession(): TerminalSessionData? {
        return _state.value.currentSession
    }
    
    /**
     * 获取指定会话
     */
    fun getSession(sessionId: String): TerminalSessionData? {
        return _state.value.sessions.find { it.id == sessionId }
    }
    
    /**
     * 清理会话资源
     */
     /*
    private fun cleanupSession(session: TerminalSessionData) {
        // 首先取消读取协程
        session.readJob?.cancel()
        
        // 然后关闭流和进程
        session.sessionWriter?.close()
        session.terminalSession?.process?.destroy()
    }
    */
    
    /**
     * 清理所有会话
     */
    fun cleanup() {
        val currentState = _state.value
        currentState.sessions.forEach { session ->
            try {
                closeSession(session.id)
            } catch (e: Exception) {
                Log.e("SessionManager", "Error cleaning up session ${session.id}", e)
            }
        }
        
        _state.value = TerminalState()
        Log.d("SessionManager", "All sessions cleaned up")
    }
} 
