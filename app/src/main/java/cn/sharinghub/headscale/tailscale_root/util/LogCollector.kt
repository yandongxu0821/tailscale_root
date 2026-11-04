package cn.sharinghub.headscale.tailscale_root.util

import cn.sharinghub.headscale.tailscale_root.core.RootShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一的日志收集器：所有日志写入 shell 侧文件
 * /data/local/tailscale/tailscaled.log。
 *
 * 这样无论 tailscaled 是被本 App 启动、还是被其他 root 工具启动，
 * App 重新打开时都能读取到完整日志。
 *
 * 日志格式：
 *   [2026-11-04 12:34:56][tag] line...
 */
object LogCollector {

    const val LOG_PATH = "/data/local/tailscale/tailscaled.log"
    private const val MAX_BYTES = 512 * 1024 // 512 KB 上限，超出时截断前 1/3

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    /**
     * 写入一条日志到 shell 日志文件
     */
    fun log(msg: String, tag: String = "app") {
        try {
            val timestamp = timeFormat.format(Date())
            val escaped = msg.replace("\n", "\\n").replace("\"", "\\\"")
            // 使用 printf 避免引号、$、反斜杠被 shell 解析
            val cmd = "printf '[%s][%s] %s\\n' '$timestamp' '$tag' '$escaped' >> $LOG_PATH"
            RootShell.exec(cmd)
        } catch (_: Exception) {
            // 日志写入不抛，避免业务异常
        }
    }

    /**
     * 追加一段多行文本到 shell 日志文件（带统一 tag）
     */
    fun logBlock(block: String, tag: String) {
        block.lineSequence().forEach { line ->
            if (line.isNotBlank()) log(line, tag)
        }
    }

    /**
     * 直接读取 shell 日志文件全部内容（返回已解码文本）
     */
    fun readAll(): String {
        val result = RootShell.exec("cat $LOG_PATH 2>/dev/null")
        return result.output.ifBlank { result.error }
    }

    /**
     * 按 tag 过滤读取 shell 日志文件
     * tag="all" 返回全部；否则返回 tag 完全匹配的行
     */
    fun readByTag(tag: String = "all"): String {
        if (tag == "all") return readAll()
        val quoted = Regex.escape(tag)
        val grep = RootShell.exec("grep -F '][$quoted] ' $LOG_PATH 2>/dev/null")
        return grep.output.ifBlank { "" }
    }

    /**
     * 清空 shell 日志文件
     */
    fun clear() {
        RootShell.exec("truncate -s 0 $LOG_PATH 2>/dev/null || > $LOG_PATH")
    }

    /**
     * 确保日志文件目录存在并赋权
     */
    fun ensureReady() {
        RootShell.exec(listOf(
            "mkdir -p /data/local/tailscale",
            "chmod 755 /data/local/tailscale",
            "touch $LOG_PATH",
            "chmod 644 $LOG_PATH"
        ))
    }

    /**
     * 周期性整理：若日志文件超过 512KB，保留后 2/3
     * （shell 侧基于 tail 实现，避免 RAM 占用）
     */
    fun trimIfNeeded() {
        val keepBytes = MAX_BYTES * 2 / 3
        val tmpPath = LOG_PATH + ".tmp"
        RootShell.exec(listOf(
            """if [ $(stat -c %s ${LOG_PATH} 2>/dev/null || echo 0) -gt ${MAX_BYTES} ]; then""",
            """  tail -c ${keepBytes} ${LOG_PATH} > ${tmpPath} && mv ${tmpPath} ${LOG_PATH}""",
            """fi"""
        ))
    }
}
