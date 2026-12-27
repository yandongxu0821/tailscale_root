package cn.sharinghub.headscale.tailscale_root.util

import android.content.Context
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.core.RootShell
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 统一的日志收集器。日志分两个来源：
 *
 *   - 应用日志：`filesDir/app.log`（**应用私有目录，不需要 root**）
 *   - daemon 日志：[DAEMON_LOG_PATH]（tailscaled 的 stdout/stderr，shell 重定向）
 *
 * 这样设计的原因：
 *   1. 应用日志用普通文件 IO 写入，不经过 su，开机时 root 尚未授权也能正常记录；
 *   2. 两条清理规则互不影响，也不存在"重写文件与 daemon 追加并发"的竞态；
 *   3. 日志页读应用日志不需要 root，更快。
 *
 * 清理策略（用户要求）：
 *   - 应用日志：**每次 App 进程启动时清空**（[init] 里同步截断）
 *   - daemon 日志：**每次启动 tailscaled 之前清空**（[clearDaemonLog]，DaemonManager 调用）
 *   - 兜底：任一文件超过 512KB 时截断保留最近约 341KB
 *
 * 读取时两个文件按行首时间戳合并排序。
 */
object LogCollector {

    const val DAEMON_LOG_PATH = "/data/local/tailscale/tailscaled.log"

    /**
     * 应用日志路径（文件系统实际位置，位于应用私有目录）。
     * 由 [init] 赋值；在 init 之前调用将回退到空路径。
     */
    @Volatile
    private var appLogFile: File? = null

    private const val MAX_BYTES = 512 * 1024        // 超过 512KB 触发自动清理
    private const val KEEP_BYTES = MAX_BYTES * 2 / 3 // 清理后保留最近约 341KB
    private const val CHECK_EVERY_WRITES = 200
    private const val BATCH_SIZE = 100
    private const val MAX_PENDING = 3000
    private const val READ_WINDOW_BYTES = 256 * 1024L

    /** daemon 行时间戳：2026/11/30 12:00:00 */
    private val DAEMON_TIME = Regex("""^(\d{4})/(\d{2})/(\d{2}) (\d{2}:\d{2}:\d{2})""")
    private val AUTH_URL_JSON = Regex("""("AuthURL"\s*:\s*")[^"]*(")""")
    private val AUTH_URL_TEXT = Regex("""(https?://\S*/a/)[^\s"'<>]+""")
    private val AUTH_KEY_ARG = Regex("""(--auth-?key=)[^\s]+""")
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val writeCount = AtomicInteger(0)

    /** 设置项：日志自动清理开关（默认开） */
    const val PREF_AUTO_CLEAN = "log_auto_clean"

    private val pending = ConcurrentLinkedQueue<String>()
    private val draining = AtomicBoolean(false)
    private val writeExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var appContext: Context? = null

    /**
     * Application 启动时调用：绑定应用日志文件并**清空**（进程级清理规则）。
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        val file = File(context.applicationContext.filesDir, "app.log")
        appLogFile = file
        runCatching {
            if (!file.exists()) file.createNewFile()
            // 每次 App 进程启动清空应用日志
            FileOutputStream(file, false).use { it.flush() }
        }
        writeCount.set(0)
    }

    /** 应用日志文件路径（用于展示/调试）。 */
    fun appLogPath(): String = appLogFile?.absolutePath ?: "app.log"

    /**
     * 写入一条应用日志（异步：只入队，立即返回，不阻塞调用线程）。
     */
    fun log(msg: String, tag: String = "app") {
        enqueue(listOf(buildLine(msg, tag)))
    }

    /** 追加一段多行文本。 */
    fun logBlock(block: String, tag: String) {
        val lines = block.lineSequence()
            .filter { it.isNotBlank() }
            .map { buildLine(it, tag) }
            .toList()
        enqueue(lines)
    }

    private fun buildLine(msg: String, tag: String): String {
        val timestamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val redacted = AUTH_URL_JSON.replace(msg, "$1<redacted>$2")
            .let { AUTH_URL_TEXT.replace(it, "$1<redacted>") }
            .let { AUTH_KEY_ARG.replace(it, "$1<redacted>") }
        val escaped = redacted.replace("\r", " ").replace("\n", "\\n")
        return "[$timestamp][$tag] $escaped"
    }

    private fun enqueue(lines: List<String>) {
        if (lines.isEmpty()) return
        pending.addAll(lines)
        scheduleDrain()
    }

    private fun scheduleDrain() {
        if (!draining.compareAndSet(false, true)) return
        try {
            writeExecutor.execute { drainLoop() }
        } catch (_: Exception) {
            draining.set(false)
        }
    }

    /** 后台写线程：批量把队列内容追加到应用日志文件。 */
    private fun drainLoop() {
        try {
            while (true) {
                val batch = ArrayList<String>(64)
                while (batch.size < BATCH_SIZE) {
                    batch.add(pending.poll() ?: break)
                }
                if (batch.isEmpty()) break
                val file = appLogFile
                if (file == null) {
                    batch.clear()
                    continue
                }
                try {
                    val sb = StringBuilder()
                    for (line in batch) sb.append(line).append('\n')
                    FileOutputStream(file, true).use { out ->
                        out.write(sb.toString().toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    afterWrite(batch.size)
                } catch (_: Exception) {
                    // 磁盘异常：丢弃本批，避免死循环
                    android.util.Log.w("LogCollector", "应用日志写入失败，丢弃 ${batch.size} 行")
                }
            }
        } finally {
            draining.set(false)
            if (pending.isNotEmpty()) scheduleDrain()
        }
    }

    private fun afterWrite(lines: Int) {
        val total = writeCount.addAndGet(lines)
        if (total < CHECK_EVERY_WRITES) return
        writeCount.set(0)
        Thread { runCatching { autoCleanIfNeeded() } }.start()
    }

    // ── 读取 ───────────────────────────────────────────────────────────

    /**
     * 读取日志尾部。
     *
     * @param tag "all" 两个来源按时间合并；"app" 仅应用日志；"daemon" 仅守护进程输出
     */
    fun readTail(maxLines: Int = 800, tag: String = "all"): String {
        val n = maxLines.coerceIn(50, 5000)
        return when (tag) {
            "app" -> readAppTail(n)
            "daemon" -> tailFile(DAEMON_LOG_PATH, n)
            else -> mergeByTime(readAppTail(n), tailFile(DAEMON_LOG_PATH, n), n)
        }
    }

    /** 读应用日志尾部（本地文件，无 root）。 */
    private fun readAppTail(lines: Int): String {
        val file = appLogFile ?: return ""
        if (!file.exists()) return ""
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                val start = (len - READ_WINDOW_BYTES).coerceAtLeast(0)
                raf.seek(start)
                val bytes = ByteArray((len - start).toInt())
                raf.readFully(bytes)
                String(bytes, Charsets.UTF_8)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(lines)
                    .joinToString("\n")
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun tailFile(path: String, lines: Int): String =
        RootShell.exec("tail -n $lines $path 2>/dev/null").output

    private fun mergeByTime(a: String, b: String, maxLines: Int): String {
        if (a.isBlank() && b.isBlank()) return ""
        return (a.lineSequence() + b.lineSequence())
            .filter { it.isNotBlank() }
            .sortedBy { lineTimeKey(it) }
            .toList()
            .takeLast(maxLines)
            .joinToString("\n")
    }

    private fun lineTimeKey(line: String): String {
        if (line.startsWith("[")) {
            val end = line.indexOf(']')
            if (end >= 12) return line.substring(1, end)
        }
        val m = DAEMON_TIME.find(line) ?: return ""
        return "${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]} ${m.groupValues[4]}"
    }

    fun readAll(): String = mergeByTime(readAppTail(Int.MAX_VALUE / 2), readDaemonAll(), Int.MAX_VALUE / 2)

    private fun readDaemonAll(): String =
        RootShell.exec("cat $DAEMON_LOG_PATH 2>/dev/null").output

    fun readByTag(tag: String = "all"): String = when (tag) {
        "app" -> readAppTail(Int.MAX_VALUE / 2)
        "daemon" -> readDaemonAll()
        else -> readAll()
    }

    // ── 清理 ───────────────────────────────────────────────────────────

    /** 清空全部日志（两个来源）。 */
    fun clear() {
        pending.clear()
        appLogFile?.let { file ->
            runCatching { FileOutputStream(file, false).use { it.flush() } }
        }
        clearDaemonLog()
        writeCount.set(0)
    }

    /**
     * 清空应用日志。每次 App 进程启动时调用（用户要求）。
     */
    fun clearAppLog() {
        pending.clear()
        appLogFile?.let { file ->
            runCatching { FileOutputStream(file, false).use { it.flush() } }
        }
    }

    /**
     * 清空 daemon 日志。每次启动 tailscaled 之前调用（用户要求）。
     * 此时 tailscaled 必定未运行（调用方已判断），不存在并发写。
     */
    fun clearDaemonLog() {
        RootShell.exec("truncate -s 0 $DAEMON_LOG_PATH 2>/dev/null || { > $DAEMON_LOG_PATH; }")
    }

    /**
     * 确保 daemon 日志目录/文件存在并赋权（需要 root）。
     * 应用日志位于应用私有目录，[init] 时已创建。
     */
    fun ensureReady() {
        RootShell.exec(listOf(
            "mkdir -p /data/local/tailscale",
            // 与 BinaryInstaller.ensurePermissions 保持一致：目录 0755，便于其他应用调用 CLI
            "chmod 0755 /data/local/tailscale",
            // 兼容清理旧版本留在 root 目录的 app.log（新版应用日志在应用私有目录）
            "rm -f /data/local/tailscale/app.log",
            "touch $DAEMON_LOG_PATH",
            "chmod 644 $DAEMON_LOG_PATH"
        ))
    }

    /** 指定日志文件大小（字节）。默认应用日志。 */
    fun fileSize(path: String? = null): Long {
        if (path == null || path == appLogPath()) return appLogFile?.length() ?: 0L
        return RootShell.exec("stat -c %s $path 2>/dev/null").output.trim().toLongOrNull() ?: 0L
    }

    fun isAutoCleanEnabled(): Boolean {
        val ctx = appContext ?: return true
        return PreferenceManager.getDefaultSharedPreferences(ctx)
            .getBoolean(PREF_AUTO_CLEAN, true)
    }

    /**
     * 自动清理：两个文件各自超过 512KB 时截断，只保留最近约 341KB。
     *
     * daemon 日志用 `cat tmp > log` 原地截断（保持 inode），
     * 否则 tailscaled 会继续写入被替换的旧文件。
     */
    fun autoCleanIfNeeded() {
        if (!isAutoCleanEnabled()) return
        appLogFile?.let { trimLocal(it) }
        if (fileSize(DAEMON_LOG_PATH) > MAX_BYTES) {
            val tmp = "$DAEMON_LOG_PATH.tmp"
            RootShell.exec(listOf(
                "tail -c $KEEP_BYTES $DAEMON_LOG_PATH > $tmp 2>/dev/null",
                "cat $tmp > $DAEMON_LOG_PATH",
                "rm -f $tmp",
                "chmod 644 $DAEMON_LOG_PATH"
            ))
        }
    }

    /** 应用日志本地截断，只保留最后 KEEP_BYTES。 */
    private fun trimLocal(file: File) {
        if (!file.exists() || file.length() <= MAX_BYTES) return
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val len = raf.length()
                val start = (len - KEEP_BYTES).coerceAtLeast(0)
                val bytes = ByteArray((len - start).toInt())
                raf.seek(start)
                raf.readFully(bytes)
                raf.seek(0)
                raf.setLength(0)
                raf.write(bytes)
            }
        } catch (_: Exception) {
        }
    }
}
