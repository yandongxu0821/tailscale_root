package cn.sharinghub.headscale.tailscale_root.core

import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader

/**
 * Root shell 命令执行统一入口。
 *
 * 执行策略（从 Android 12 上的 SuperSU NativeAccess 泄漏问题出发重新设计）：
 *   1. 优先走 [PersistentSu]：单个长期存活的 su 进程，所有命令写管道执行。
 *      整个 App 生命周期只 fork 一次 su，NativeAccess 泄漏降到零。
 *   2. PersistentSu fork 失败或进程死掉无法重启时，fallback 到
 *      [execFallback]：把全部命令拼成一次 `su -c "cmd1; cmd2; ..."`，
 *      依然只 fork 一次 su（避免多条 exec(String) 每条都 fork）。
 *
 * 注意：
 *   - [PersistentSu.execStreaming] 不适合逐行回调场景（tailscale ping 需要实时输出），
 *     所以 execStreaming 仍保留原有行为（但改成单次 su -c 合并命令）。
 *   - 任何需要实时输出回调的调用方都应该走 execStreaming。
 */
object RootShell {

    data class CommandResult(
        val success: Boolean,
        val output: String,
        val error: String,
        val exitCode: Int? = null,
    )

    fun exec(cmd: String): CommandResult = exec(listOf(cmd))

    fun exec(commands: List<String>): CommandResult {
        // 优先 PersistentSu
        PersistentSu.ensureStarted()
        val psResult = PersistentSu.exec(commands)
        if (psResult != null) return psResult

        // 兜底：fallback，仍然只 fork 一次 su
        return execFallback(commands)
    }

    /**
     * PersistentSu 不可用时的兜底通道。
     * 用 `su -c "cmd1; cmd2; cmd3"` 一次跑完，避免每条命令单独 fork。
     */
    internal fun execFallback(commands: List<String>): CommandResult {
        // 用 && 串联，单条命令失败后剩余不再执行
        val joined = commands.joinToString(" && ")
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", joined))
            val stdout = process.inputStream.bufferedReader().useLines { it.joinToString("\n") }
            val stderr = process.errorStream.bufferedReader().useLines { it.joinToString("\n") }
            val exitCode = process.waitFor()
            CommandResult(
                success = exitCode == 0,
                output = stdout.trim(),
                error = stderr.trim(),
                exitCode = exitCode,
            )
        } catch (e: Exception) {
            CommandResult(false, "", e.message ?: "Exception")
        }
    }

    /**
     * 执行多条 root 命令，并逐行回调 stdout（用于实时展示输出）。
     *
     * 不走 PersistentSu（帧同步会阻塞实时回调），而是用一次
     * `su -c "cmd1; cmd2; ..."` 跑完所有命令，stdout 逐行推送。
     * 仍然只 fork 一次 su。
     */
    fun execStreaming(
        commands: List<String>,
        onLine: (String) -> Unit,
        shouldCancel: () -> Boolean = { false },
        onCancel: () -> Unit = {},
    ): CommandResult {
        val joined = commands.joinToString(" && ")
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", joined))
            val stdout = StringBuilder()
            val stderr = StringBuilder()

            val outThread = Thread {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach {
                        stdout.appendLine(it)
                        onLine(it)
                    }
                }
            }
            val errThread = Thread {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { stderr.appendLine(it) }
                }
            }
            outThread.start()
            errThread.start()

            var exitCode: Int? = null
            var cancelled = false
            var cancelDeadline = 0L
            while (exitCode == null) {
                try {
                    exitCode = process.exitValue()
                    break
                } catch (_: IllegalThreadStateException) {
                    // 进程仍在运行，继续检查取消标记。
                }

                if (!cancelled && shouldCancel()) {
                    cancelled = true
                    cancelDeadline = System.currentTimeMillis() + 3_000L
                    runCatching { onCancel() }
                    runCatching { process.destroy() }
                }
                if (cancelled && System.currentTimeMillis() >= cancelDeadline) break
                Thread.sleep(100L)
            }

            if (exitCode == null) {
                outThread.join(500L)
                errThread.join(500L)
            } else {
                outThread.join()
                errThread.join()
            }

            CommandResult(
                success = exitCode == 0 && !cancelled,
                output = stdout.toString().trim(),
                error = when {
                    cancelled -> "命令已取消"
                    else -> stderr.toString().trim()
                },
                exitCode = exitCode,
            )
        } catch (e: Exception) {
            CommandResult(false, "", e.message ?: "Exception")
        }
    }

    /**
     * 只写入命令、不等待结果的快捷通道（用于日志等高频低价值写入）。
     * 优先走 PersistentSu 管道；不可用时退化为普通 exec。
     */
    fun write(commands: List<String>): Boolean {
        if (commands.isEmpty()) return true
        PersistentSu.ensureStarted()
        if (PersistentSu.writeLines(commands)) return true
        return execFallback(commands).success
    }

    /** 快捷判断命令是否成功。 */
    fun isSuccess(cmd: String): Boolean = exec(cmd).success
}
