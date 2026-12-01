package com.ai.assistance.operit.terminal

import android.util.Log
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal enum class PtyProcessProbeResult {
    ALIVE,
    DEAD,
}

internal fun ptyProcessExitValue(probeResult: PtyProcessProbeResult): Int =
    when (probeResult) {
        PtyProcessProbeResult.DEAD -> -1 // Process disappearance does not establish a successful exit.
        PtyProcessProbeResult.ALIVE -> throw IllegalThreadStateException("Process hasn't exited")
    }

open class Pty(
    val process: Process,
    val masterFd: FileDescriptor?,
    private val ptyMaster: Int,
    val stdout: InputStream,
    val stdin: OutputStream
) {
    private var sessionOwner: SessionProcessIdentity? = null

    /** Retire this PTY's local process session; SSH has no local ownership guarantee. */
    suspend fun terminateSession(timeoutMs: Long): Boolean =
        sessionOwner?.let { terminatePtySession(it, timeoutMs) } ?: false

    /**
     * The live processes of this PTY's session on this device as (pid, start time); null when they
     * cannot all be seen. For an SSH session these are only the local client's processes.
     */
    fun sessionMembers(): Set<Pair<Int, Long>>? = sessionOwner?.let(::ptySessionMembers)

    // 为本地终端提供的便利构造函数
    constructor(process: Process, masterFd: FileDescriptor, ptyMaster: Int) : this(
        process = process,
        masterFd = masterFd,
        ptyMaster = ptyMaster,
        stdout = FileInputStream(masterFd),
        stdin = FileOutputStream(masterFd)
    )

    fun waitFor(): Int {
        return process.waitFor()
    }

    fun destroy() {
        process.destroy()
        try {
            // It's important to close the master FD to signal EOF to the process
            stdout.close()
            stdin.close()
        } catch (e: IOException) {
            Log.e("Pty", "Error closing PTY streams", e)
        }
    }

    companion object {
        private const val TAG = "Pty"

        init {
            try {
                System.loadLibrary("pty")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load libpty.so", e)
                // Handle error appropriately, maybe disable PTY functionality
            }
        }

        @Throws(IOException::class)
        fun start(command: Array<String>, environment: Map<String, String>, workingDir: File): Pty {
            val envArray = environment.map { "${it.key}=${it.value}" }.toTypedArray()

            // This will return an array of two integers: { pid, masterFd }
            val processInfo = createSubprocess(command, envArray, workingDir.absolutePath)
            val pid = processInfo[0]
            val masterFdInt = processInfo[1]

            if (pid <= 0 || masterFdInt <= 0) {
                throw IOException("Failed to create subprocess with PTY. pid=$pid, fd=$masterFdInt")
            }

            val fileDescriptor = Reflect.getFileDescriptor(masterFdInt)
            val ownerIdentity = readSessionProcess(pid)?.copy(sessionId = pid)
            
            // We need a Process object to manage the subprocess lifetime
            val dummyProcess = object : Process() {
                @Volatile private var reapedExitCode: Int? = null

                override fun destroy() {
                    // Teardown may already have reaped the leader. Never signal a reused PID.
                    if (ownerIdentity == null) return
                    fun signalIfOwned(signal: Int) {
                        val current = readSessionProcess(pid) ?: return
                        if (current.startTime == ownerIdentity.startTime) {
                            Os.kill(pid, signal)
                        }
                    }
                    // Legacy close signals only the leader. Fault recovery uses terminateSession.
                    try {
                        signalIfOwned(OsConstants.SIGHUP)
                    } catch (e: Exception) {
                        // Ignore
                    }
                    
                    // Send SIGKILL to ensure the process is dead immediately
                    try {
                        signalIfOwned(OsConstants.SIGKILL)
                    } catch (e: Exception) {
                        // Ignore
                    }
                }

                override fun exitValue(): Int {
                    reapedExitCode?.let { return it }
                    val current = readSessionProcess(pid)
                    if (ownerIdentity != null && current != null) {
                        if (current.startTime != ownerIdentity.startTime) {
                            reapedExitCode = -1
                            return -1
                        }
                        if (current.state == "Z" || current.state == "X") {
                            // kill(pid, 0) also succeeds for zombies. Reap our exited child.
                            return waitFor()
                        }
                    }
                    val probeResult =
                        try {
                            Os.kill(pid, 0)
                            PtyProcessProbeResult.ALIVE
                        } catch (error: ErrnoException) {
                            if (error.errno == OsConstants.ESRCH) {
                                PtyProcessProbeResult.DEAD
                            } else {
                                // Permission and transient probe failures do not establish that
                                // the child exited. Treat them as alive to avoid killing a valid
                                // PTY session through Process.isAlive's false path.
                                PtyProcessProbeResult.ALIVE
                            }
                        }
                    return ptyProcessExitValue(probeResult)
                }

                override fun getErrorStream(): InputStream? = null
                override fun getInputStream(): InputStream? = null
                override fun getOutputStream(): OutputStream? = null

                override fun waitFor(): Int {
                    // exitValue may reap a zombie first. Keep the status for subsequent callers,
                    // and never issue a second waitpid for a PID that may already be reused.
                    return synchronized(this) {
                        reapedExitCode ?: Companion.waitFor(pid).also { reapedExitCode = it }
                    }
                }
            }
            
            return Pty(dummyProcess, fileDescriptor, masterFdInt).also {
                // forkpty's parent may run before the child finishes setsid. The start time
                // identifies our child; the expected SID is its PID and is checked at teardown.
                it.sessionOwner = ownerIdentity
            }
        }

        private external fun createSubprocess(cmdArray: Array<String>, envArray: Array<String>, workingDir: String): IntArray

        private external fun waitFor(pid: Int): Int
        
        /**
         * 获取终端标志位
         * bit 0: ICANON - canonical mode (line-buffered input)
         * bit 1: ECHO - echo input characters
         * bit 2: ISIG - generate signals for special characters
         * bit 3: IEXTEN - enable extended input processing
         */
        private external fun getTerminalFlags(fd: Int): Int
        
        /**
         * 获取可读字节数（用于检测是否有输出等待读取）
         */
        private external fun getAvailableBytes(fd: Int): Int
    }
    
    /**
     * 获取 PTY 模式信息
     */
    open fun getPtyMode(): PtyMode {
        if (ptyMaster <= 0) {
            // SSH 等远程终端返回默认模式
            return PtyMode(
                isCanonicalMode = true,
                isEchoEnabled = true,
                isSignalEnabled = true,
                isExtendedEnabled = true,
                availableBytes = 0
            )
        }
        
        val flags = Companion.getTerminalFlags(ptyMaster)
        val availableBytes = Companion.getAvailableBytes(ptyMaster)
        
        return PtyMode(
            isCanonicalMode = (flags and 0x01) != 0,
            isEchoEnabled = (flags and 0x02) != 0,
            isSignalEnabled = (flags and 0x04) != 0,
            isExtendedEnabled = (flags and 0x08) != 0,
            availableBytes = availableBytes
        )
    }
    
    /**
     * 设置 PTY 窗口大小
     * @param rows 行数
     * @param cols 列数
     * @return true 表示成功，false 表示失败
     */
    open fun setWindowSize(rows: Int, cols: Int): Boolean {
        if (ptyMaster <= 0) {
            // SSH 等远程终端由子类实现
            return false
        }
        
        val result = setPtyWindowSize(ptyMaster, rows, cols)
        if (result == 0) {
            Log.d("Pty", "PTY window size updated to ${rows}x${cols}")
            return true
        } else {
            Log.e("Pty", "Failed to set PTY window size to ${rows}x${cols}")
            return false
        }
    }
    
    private external fun setPtyWindowSize(fd: Int, rows: Int, cols: Int): Int
}

/**
 * PTY 模式信息
 * 用于检测终端是否处于交互式输入状态
 */
data class PtyMode(
    val isCanonicalMode: Boolean,  // true = 行缓冲模式（正常命令），false = 字符模式（交互式输入）
    val isEchoEnabled: Boolean,     // 是否回显输入
    val isSignalEnabled: Boolean,   // 是否启用信号处理
    val isExtendedEnabled: Boolean, // 是否启用扩展处理
    val availableBytes: Int         // 可读字节数
) {
    /**
     * 判断是否正在等待交互式输入
     * 
     * 两种场景：
     * 1. 非规范模式（Node.js REPL, Python REPL）：禁用 ICANON，字符模式输入
     * 2. 规范模式但等待输入（apt upgrade, sudo）：保持 ICANON，但输出已停止
     */
    fun isWaitingForInput(): Boolean {
        // 场景 1: 非规范模式 = REPL（Node/Python）
        if (!isCanonicalMode && availableBytes == 0) {
            return true
        }
        
        // 场景 2: 规范模式但输出已停止 = 等待确认（apt/sudo）
        // 条件：缓冲区为空（输出已停止）
        if (availableBytes == 0) {
            // 需要由上层结合命令状态判断（是否有命令正在执行）
            return true
        }
        
        return false
    }
}

// Reflection helper to create FileDescriptor from an int fd.
object Reflect {
    fun getFileDescriptor(fd: Int): FileDescriptor {
        val fileDescriptor = FileDescriptor()
        try {
            val field = FileDescriptor::class.java.getDeclaredField("descriptor")
            field.isAccessible = true
            field.set(fileDescriptor, fd)
        } catch (e: Exception) {
            throw IOException("Failed to create FileDescriptor from integer fd", e)
        }
        return fileDescriptor
    }
}
