package cn.sharinghub.headscale.tailscale_root.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 独立的流式 root 进程执行 tailscale up，避免 PersistentSu 的 30 秒帧超时。 */
object TailscaleUpRunner {
    private const val PID_PREFIX = "__TAILSCALE_UP_PID__="

    fun run(
        config: UpConfig?,
        timeoutSeconds: Int,
        authKey: String = "",
        forceReauth: Boolean = false,
        reset: Boolean = false,
        onOutput: (TailscaleUpOutput) -> Unit = {},
        shouldCancel: () -> Boolean = { false },
    ): RootShell.CommandResult {
        val command = TailscaleUpCommand.build(
            config = config,
            timeoutSeconds = timeoutSeconds,
            authKey = authKey,
            forceReauth = forceReauth,
            reset = reset,
        )
        val pid = AtomicInteger(-1)
        val parsedCount = AtomicInteger(0)
        val sawPayload = AtomicBoolean(false)
        val parseError = AtomicReference<String?>(null)
        val parser = UpJsonStreamParser()

        // exec 让 shell 与 tailscale up 共用 PID，取消时可精确终止登录进程。
        val wrappedCommand = "printf '$PID_PREFIX%s\\n' \$\$; exec $command"
        val result = RootShell.execStreaming(
            commands = listOf(wrappedCommand),
            onLine = { line ->
                if (!line.startsWith(PID_PREFIX) && line.isNotBlank()) sawPayload.set(true)
                if (line.startsWith(PID_PREFIX)) {
                    val runningPid = line.substringAfter(PID_PREFIX).trim().toIntOrNull() ?: -1
                    pid.set(runningPid)
                    if (runningPid > 0 && shouldCancel()) {
                        RootShell.exec("kill $runningPid 2>/dev/null")
                    }
                } else if (parseError.get() == null) {
                    try {
                        parser.appendLine(line).forEach { json ->
                            parsedCount.incrementAndGet()
                            onOutput(TailscaleUpOutput.parse(json))
                        }
                    } catch (e: Exception) {
                        parseError.set(e.message ?: e.javaClass.name)
                    }
                }
            },
            shouldCancel = shouldCancel,
            onCancel = {
                val runningPid = pid.get()
                if (runningPid > 0) {
                    RootShell.exec("kill $runningPid 2>/dev/null")
                }
            },
        )

        parseError.get()?.let {
            return result.copy(
                success = false,
                error = "tailscale up --json 输出格式不兼容：$it",
            )
        }
        // 已 Running 时 up --json 可不输出 JSON，退出码 0 即成功；有非 JSON 输出才判格式错误。
        if (result.success && parsedCount.get() == 0 && sawPayload.get()) {
            return result.copy(
                success = false,
                error = "tailscale up --json 未返回可解析的结构化结果",
            )
        }
        return result
    }
}
