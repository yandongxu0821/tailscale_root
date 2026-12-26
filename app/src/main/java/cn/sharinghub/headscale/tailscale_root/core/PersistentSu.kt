package cn.sharinghub.headscale.tailscale_root.core

import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 单个长期存活的 root shell 进程，所有 shell 命令写管道执行，
 * 避免每次 su 都 fork 新进程导致 SuperSU NativeAccess 广播进程泄漏。
 *
 * 帧同步协议：每条命令序列执行完后追加两条 marker：
 *   echo "__SU_RC__=<rc> __SU_ID__=<id>"
 *   echo "__SU_END__=<id>"
 * 读线程只把带**当前帧 id** 的 marker 归属到该帧，其他一律丢弃，
 * 保证上一条超时命令的迟到输出不会污染下一条命令。
 *
 * 并发模型（重要）：
 *   - [execMutex]  串行化整个 exec（含等待结果），避免两条命令交错写管道
 *   - [stateLock]  只保护 proc/writer/currentFrame 这些共享状态
 *   - 每条命令有独立的 [Frame]（独立 lock/condition/output），
 *     等待结果时只释放该帧自己的锁，不会像以前用全局 Condition 那样
 *     在 await() 时把全局锁放掉、让另一条命令插进来清空缓冲。
 *
 * 进程死亡 / 超时会重启 shell 并重试一次（受 [MAX_RETRY] 限制）。
 */
object PersistentSu {

    private const val RC_PREFIX = "__SU_RC__="
    private const val ID_PREFIX = "__SU_ID__="
    private const val END_PREFIX = "__SU_END__="
    private const val CMD_TIMEOUT_MS = 30_000L
    private const val MAX_OUTPUT_CHARS = 2 * 1024 * 1024
    private const val MAX_RETRY = 1

    /** 串行化整个 exec（包括等待结果），保证命令不交错 */
    private val execMutex = ReentrantLock()

    /** 保护 proc / writer / reader / currentFrame 等共享状态（持锁时间极短） */
    private val stateLock = ReentrantLock()

    @Volatile private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: java.io.BufferedReader? = null
    @Volatile private var alive = false
    @Volatile private var shutdownFlag = false
    @Volatile private var currentFrame: Frame? = null
    private var execSeq = 0L
    /** NativeAccess 清理只在本进程内做一次 */
    private var strayCleaned = false

    /** 一次 exec 的结果容器，独立锁，避免与全局状态锁耦合 */
    private class Frame(val id: Long) {
        val lock = ReentrantLock()
        val cond = lock.newCondition()
        val sb = StringBuilder()
        var rc: Int? = null
        var ended = false
    }

    /** fork 长期 su 进程，返回 true 表示成功。幂等。 */
    fun ensureStarted(): Boolean {
        stateLock.withLock {
            if (alive && isProcAlive(proc)) return true
            return startLocked()
        }
    }

    /**
     * 执行一条命令序列。自动 append marker、解析退出码、死亡/超时自动重试一次。
     * fork 失败时返回 null（调用方 fallback 到单次 su -c）。
     */
    fun exec(commands: List<String>): RootShell.CommandResult? {
        if (commands.isEmpty()) return RootShell.CommandResult(true, "", "")
        execMutex.withLock {
            var attempt = 0
            while (true) {
                val frame = writeFrameLocked(commands) ?: return null

                val deadline = System.currentTimeMillis() + CMD_TIMEOUT_MS
                frame.lock.withLock {
                    while (frame.rc == null && !frame.ended &&
                        alive && System.currentTimeMillis() < deadline
                    ) {
                        val waitMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                        if (waitMs <= 0) break
                        try {
                            // 只释放本帧的锁，execMutex 依然被当前线程持有
                            frame.cond.await(waitMs.coerceAtMost(500L), TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return RootShell.CommandResult(false, frame.sb.toString().trim(), "PersistentSu 被中断")
                        }
                    }
                }

                val rc = frame.rc
                val text = frame.sb.toString().trim()
                stateLock.withLock { if (currentFrame === frame) currentFrame = null }

                if (rc != null) {
                    return RootShell.CommandResult(rc == 0, text, "", rc)
                }

                // 超时或进程死亡：重启 shell 丢掉管道残留，再试一次
                stateLock.withLock { markDeadLocked() }
                if (attempt < MAX_RETRY) {
                    stateLock.withLock { if (!startLocked()) return null }
                    attempt++
                    continue
                }
                return RootShell.CommandResult(false, text, "PersistentSu 超时")
            }
        }
    }

    /** 写命令 + marker，返回本次的 Frame；进程不可用返回 null。 */
    private fun writeFrameLocked(commands: List<String>): Frame? {
        stateLock.withLock {
            if (!alive || !isProcAlive(proc)) {
                alive = false
                if (!startLocked()) return null
            }
            val w = writer ?: return null
            val frame = Frame(++execSeq)
            currentFrame = frame
            val id = frame.id
            return try {
                for (cmd in commands) {
                    w.write(cmd)
                    w.newLine()
                }
                // 注意：marker 前面必须先输出一个换行。
                // tailscale status --json 这类命令的输出结尾不带换行，
                // 直接 echo 会把 marker 拼到最后一行数据后面（"}" + "__SU_RC__=0"），
                // 导致 marker 永远匹配不上、命令被误判超时。
                w.write("__su_rc=\$?; printf '\\n$RC_PREFIX%s $ID_PREFIX$id\\n' \"\$__su_rc\"")
                w.newLine()
                w.write("printf '\\n$END_PREFIX$id\\n'")
                w.newLine()
                w.flush()
                frame
            } catch (_: IOException) {
                markDeadLocked()
                null
            }
        }
    }

    /**
     * 批量写入命令，不等待结果（日志这类高频低价值写入）。
     * 不占用 [execMutex]，但会等当前 exec 把整帧写完（stateLock 很短）。
     */
    fun writeLines(commands: List<String>): Boolean {
        if (commands.isEmpty()) return true
        stateLock.withLock {
            if (!alive || !isProcAlive(proc)) {
                alive = false
                if (!startLocked()) return false
            }
            val w = writer ?: return false
            return try {
                for (cmd in commands) {
                    w.write(cmd)
                    w.newLine()
                }
                w.flush()
                true
            } catch (_: IOException) {
                markDeadLocked()
                false
            }
        }
    }

    /** App 进程结束时清理长期 su。 */
    fun shutdown() {
        stateLock.withLock {
            shutdownFlag = true
            alive = false
            if (isProcAlive(proc)) {
                runCatching { proc?.destroy() }
            }
            proc = null
            writer = null
            reader = null
            currentFrame?.lock?.withLock {
                currentFrame?.ended = true
                currentFrame?.cond?.signalAll()
            }
            currentFrame = null
        }
    }

    // ---------- 内部实现（调用方需持有 stateLock） ----------

    private fun startLocked(): Boolean {
        markDeadLocked()
        shutdownFlag = false
        return try {
            val p = ProcessBuilder("su")
                .redirectErrorStream(true)
                .start()
            proc = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream))
            reader = p.inputStream.bufferedReader()
            alive = true
            Thread(::readLoop, "PersistentSu-reader").apply {
                isDaemon = true
                start()
            }
            Thread.sleep(200) // 给 shell + SuperSU 初始化时间
            // 这次 fork su 会产生 1 个挂死的 SuperSU NativeAccess 进程，顺手干掉
            killStrayNativeAccessOnce()
            true
        } catch (_: Exception) {
            proc = null
            alive = false
            false
        }
    }

    private fun markDeadLocked() {
        alive = false
        if (isProcAlive(proc)) {
            runCatching { proc?.destroy() }
        }
        proc = null
        writer = null
        reader = null
    }

    /**
     * 判断进程是否仍在运行。
     * 不能用 Process.isAlive()（API 26+），5.x 上会 NoSuchMethodError 崩溃。
     */
    private fun isProcAlive(p: Process?): Boolean {
        if (p == null) return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: Exception) {
            false
        }
    }

    /** fork 后清掉 SuperSU 的 NativeAccess 泄漏进程（每个 App 进程只做一次）。 */
    private fun killStrayNativeAccessOnce() {
        if (strayCleaned) return
        val w = writer ?: return
        try {
            w.write("for p in /proc/[0-9]*; do grep -q 'NativeAccess' \$p/cmdline 2>/dev/null && kill -9 \${p##*/} 2>/dev/null; done")
            w.newLine()
            w.flush()
            strayCleaned = true
        } catch (_: Exception) {
            // 写失败不影响主流程
        }
    }

    /** 持续扫描 su 的 stdout，把输出/marker 归属到当前帧。 */
    private fun readLoop() {
        val r = reader ?: return
        try {
            while (!shutdownFlag) {
                val line = r.readLine() ?: break
                val frame = currentFrame
                when {
                    line.startsWith(END_PREFIX) -> {
                        val id = line.substringAfter(END_PREFIX).trim().toLongOrNull()
                        if (frame != null && id == frame.id) {
                            frame.lock.withLock {
                                frame.ended = true
                                frame.cond.signalAll()
                            }
                        }
                    }
                    line.startsWith(RC_PREFIX) -> {
                        // 格式：__SU_RC__=<rc> __SU_ID__=<id>
                        val rest = line.substringAfter(RC_PREFIX).trim()
                        val rc = rest.substringBefore(' ').trim().toIntOrNull()
                        val id = rest.substringAfter(ID_PREFIX, "").trim().toLongOrNull()
                        if (frame != null && id == frame.id) {
                            frame.lock.withLock {
                                frame.rc = rc
                                frame.cond.signalAll()
                            }
                        }
                    }
                    else -> {
                        if (frame != null) {
                            frame.lock.withLock {
                                if (frame.sb.length < MAX_OUTPUT_CHARS) frame.sb.appendLine(line)
                            }
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // su 的 stdout 已关闭，正常退出
        } catch (_: Exception) {
        }

        // 线程退出 = su 进程没了：标记 dead 并唤醒等待中的帧
        stateLock.withLock { alive = false }
        currentFrame?.lock?.withLock {
            currentFrame?.ended = true
            currentFrame?.cond?.signalAll()
        }
    }
}
