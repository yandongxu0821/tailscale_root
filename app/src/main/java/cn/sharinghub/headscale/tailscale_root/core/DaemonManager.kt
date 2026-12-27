package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

object DaemonManager {

    const val BINARY_PATH = "/data/local/tailscale"
    /** 状态单独放子目录：tailscaled 会把自己的状态目录改成 0700，放子目录可避免影响安装目录的 0755。 */
    private const val STATE_DIR = "/data/local/tailscale/state"
    private const val STATE_PATH = "$STATE_DIR/state.json"
    private const val SOCKET_PATH = "/data/local/tailscale/tailscaled.sock"
    private const val PORT = 41641

    fun startDaemon(context: Context, useProxy: Boolean = false): Boolean {
        // 避免重复启动导致多个 tailscaled 实例
        if (isRunning()) {
            LogCollector.log("tailscaled 已在运行，跳过启动", "app")
            return true
        }

        LogCollector.log("tailscaled 正在启动...", "app")

        try {
            // 启动前准备
            LogCollector.ensureReady()

            RootShell.exec(listOf(
                "setenforce 0",
                "mkdir -p /dev/net",
                "ln -sf /dev/tun /dev/net/tun",
                "rm -f $SOCKET_PATH",
                "mkdir -p $STATE_DIR",
                "chmod 0755 $STATE_DIR",
                // 旧版本把 state.json 直接放在安装目录，首次启动时迁移到子目录
                "if [ -f /data/local/tailscale/state.json ] && [ ! -f $STATE_PATH ]; then mv -f /data/local/tailscale/state.json $STATE_PATH; fi",
                "chmod 755 ${BinaryInstaller.getTailscaledPath()}",
                "chmod 755 ${BinaryInstaller.getTailscalePath()}"
            ))
            // 安装目录固定 0755、二进制 0755，其他应用可遍历目录调用 CLI
            BinaryInstaller.ensurePermissions()

            // 构造 tailscaled 命令行。
            // tailscaled 本身没有 --logfile 参数，全部日志靠 shell 重定向落盘。
            // --statedir 提供 Taildrop 的存储目录，缺少时接收文件会报
            // “Taildrop disabled; no storage directory”。
            val tailscaleCmd = "${BinaryInstaller.getTailscaledPath()} " +
                    "--tun=tailscale0 " +
                    "--state=$STATE_PATH " +
                    "--statedir=$STATE_DIR " +
                    "--socket=$SOCKET_PATH " +
                    "--port=$PORT"

            val fullCmd = if (useProxy) {
                val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                val useSocks = prefs.getBoolean("proxy_use_socks", true)
                val socks5 = prefs.getString("socks5_proxy_url", "socks5://127.0.0.1:1080").orEmpty().trim()
                val httpProxy = prefs.getString("http_proxy_url", "http://127.0.0.1:8080").orEmpty().trim()

                val envPrefix = if (useSocks && socks5.isNotBlank()) {
                    // SOCKS5：套 ALL_PROXY + HTTP_PROXY + HTTPS_PROXY
                    "export ALL_PROXY=$socks5; " +
                    "export HTTP_PROXY=$socks5; " +
                    "export HTTPS_PROXY=$socks5; "
                } else if (!useSocks && httpProxy.isNotBlank()) {
                    // HTTP：只设 HTTP_PROXY + HTTPS_PROXY
                    "unset ALL_PROXY; " +
                    "export HTTP_PROXY=$httpProxy; " +
                    "export HTTPS_PROXY=$httpProxy; "
                } else {
                    // 开关打开但对应 URL 为空 — 不设代理 env，打日志提示
                    LogCollector.log("use_proxy=true 但代理 URL 为空（useSocks=$useSocks），跳过代理环境变量", "app")
                    ""
                }

                val activeType = if (useSocks) "SOCKS5" else "HTTP"
                val activeUrl = if (useSocks) socks5 else httpProxy
                LogCollector.log("使用代理: $activeType ${activeUrl.ifBlank { "(空)" }}", "app")

                envPrefix + tailscaleCmd
            } else {
                tailscaleCmd
            }

            // 日志文件路径（daemon 独立文件；UI 读取时与应用日志按时间合并）
            val logPath = LogCollector.DAEMON_LOG_PATH

            // 每次启动 tailscaled 之前清空旧的 daemon 日志
            LogCollector.clearDaemonLog()

            // shell 重定向：tailscaled 的 stdout+stderr 全部追加到日志文件
            val finalCmd = "$fullCmd >> $logPath 2>&1 &"

            LogCollector.log("执行：$finalCmd", "app")
            val result = RootShell.exec(finalCmd)
            LogCollector.log("root 命令返回 success=${result.success}", "app")

            // 轮询等待进程真正出现（开机时系统繁忙，启动可能偏慢）
            var started = isRunning()
            var waited = 1_500
            while (!started && waited < 6_000) {
                Thread.sleep(1_000)
                waited += 1_000
                started = isRunning()
            }

            LogCollector.log(
                if (started) "tailscaled 启动完成" else "⚠ tailscaled 未检测到运行进程",
                "app"
            )
            return started

        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.name
            LogCollector.log("tailscaled 启动异常：$msg", "app")
            return false
        }
    }

    /**
     * 停止 tailscaled 守护进程
     */
    fun stopDaemon(): Boolean {
        val commands = listOf(
            "pkill tailscaled",
            "rm -rf $SOCKET_PATH"
        )
        val result = RootShell.exec(commands)
        LogCollector.log("tailscaled 停止：success=${result.success}", "app")
        return result.success
    }

    /**
     * 建立 tailscale 网络连接。所有入口共用 UpConfig 和结构化 up 执行器。
     */
    fun tailscaleUp(
        context: Context,
        authKey: String? = null,
        timeoutSeconds: Int = 120,
    ): RootShell.CommandResult {
        return try {
            val config = UpConfigStore.load(context)
            val key = authKey.orEmpty()
            val displayCommand = TailscaleUpCommand.redactAuthKey(
                TailscaleUpCommand.build(config, timeoutSeconds, key),
                key,
            )
            LogCollector.log("执行：$displayCommand", "app")
            val result = TailscaleUpRunner.run(config, timeoutSeconds, key)
            LogCollector.log(
                "tailscale up 结束：exitCode=${result.exitCode ?: "未知"}，${result.error}",
                "app",
            )
            result
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.name
            LogCollector.log("tailscale up 启动失败：$message", "app")
            RootShell.CommandResult(false, "", message)
        }
    }

    /**
     * 断开 tailscale 网络连接
     */
    fun tailscaleDown(): RootShell.CommandResult {
        val cmd = listOf(
            "cd $BINARY_PATH",
            "${BinaryInstaller.getTailscalePath()} --socket=$SOCKET_PATH down"
        )
        val result = RootShell.exec(cmd)
        LogCollector.logBlock("== tailscale down ==\nrc=${if (result.success) "ok" else "fail"}\n${result.output}", "app")
        return result
    }

    /**
     * 获取当前连接状态（tailscale status 文本）
     */
    fun getStatus(): RootShell.CommandResult {
        return RootShell.exec(
            "${BinaryInstaller.getTailscalePath()} --socket=$SOCKET_PATH status"
        )
    }

    /**
     * 获取当前连接状态（tailscale status --json）
     */
    fun getStatusJson(): RootShell.CommandResult {
        return RootShell.exec(
            "${BinaryInstaller.getTailscalePath()} --socket=$SOCKET_PATH status --json"
        )
    }

    fun getStatusSnapshot(): TailscaleStatus {
        val result = getStatusJson()
        if (!result.success) {
            throw IllegalStateException(result.error.ifBlank { result.output }.ifBlank { "status 读取失败" })
        }
        return TailscaleStatus.parse(result.output)
    }

    /**
     * 对指定设备执行 tailscale ping（默认 10 次，逐行回调便于实时绘制）
     */
    fun tailscalePing(target: String, onLine: (String) -> Unit): RootShell.CommandResult {
        val cmd = listOf(
            "cd $BINARY_PATH",
            "${BinaryInstaller.getTailscalePath()} --socket=$SOCKET_PATH ping --until-direct=false $target"
        )
        val result = RootShell.execStreaming(cmd, onLine)
        LogCollector.logBlock(
            "== tailscale ping --until-direct=false $target ==\nrc=${if (result.success) "ok" else "fail"}\n${result.output}",
            "app"
        )
        result.error.takeIf { it.isNotBlank() }?.let {
            LogCollector.logBlock("stderr:\n$it", "app")
        }
        return result
    }

    /**
     * 获取 tailscale netcheck 结果
     */
    fun getNetCheck(): RootShell.CommandResult {
        return RootShell.exec(
            "${BinaryInstaller.getTailscalePath()} --socket=$SOCKET_PATH netcheck"
        )
    }

    /**
     * 从 status 输出提取 100.x 的 Tailscale IP
     */
    fun getTailscaleIP(): String? {
        val result = getStatus()
        if (!result.success) return null
        val regex = Regex("""^100\.\d+\.\d+\.\d+""", RegexOption.MULTILINE)
        return regex.find(result.output)?.value
    }

    /**
     * 从 Taildrop 接收文件到 /sdcard/Download/Taildrop
     */
    fun recvFileFromTaildrop(): RootShell.CommandResult {
        val cmd = "${BinaryInstaller.getTailscalePath()} " +
                "--socket=$SOCKET_PATH file get --verbose /sdcard/Download/Taildrop/"
        val result = RootShell.exec(cmd)
        LogCollector.logBlock("== tailscale file get ==\nrc=${if (result.success) "ok" else "fail"}\n${result.output}", "app")
        return result
    }

    /**
     * tailscaled 是否已运行。
     *
     * 合并成单次 shell：pidof 快但某些机型没有，fallback 扫描 /proc/<pid>/comm。
     *
     * 绝对不能在这条命令里用 `exit`：它在 PersistentSu 的长驻 shell 中执行，
     * `exit` 会直接杀掉长驻 shell，导致拿不到 marker、命令超时返回失败
     * （表现为"守护进程明明在跑却显示未运行"）。
     * 用 break 跳出循环即可。
     *
     * 注意：不能用 `ps | grep tailscaled` 判断——执行该命令的 shell 命令行里本身就含
     * "tailscaled" 字样，grep 会匹配到自身，导致永远返回"运行中"。
     */
    fun isRunning(): Boolean {
        val probe = RootShell.exec(
            // 先试 pidof（最快），再扫 /proc/<pid>/comm 精确比对
            "pidof tailscaled 2>/dev/null | grep -q . && echo FOUND || " +
                "{ for f in /proc/[0-9]*/comm; do " +
                "c=\$(cat \$f 2>/dev/null); " +
                "[ \"\$c\" = tailscaled ] && echo FOUND && break; " +
                "done; }"
        )
        return probe.output.contains("FOUND")
    }

    /**
     * tailscale 在线状态
     */
    fun isOnline(): Boolean {
        return try {
            val result = getStatusJson()
            if (!result.success) return false

            val json = org.json.JSONObject(result.output)
            json.optJSONObject("Self")?.optBoolean("Online", false) ?: false
        } catch (e: Exception) {
            LogCollector.log("检查在线状态失败：${e.message}", "app")
            false
        }
    }
}
