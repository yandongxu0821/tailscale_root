package cn.sharinghub.headscale.tailscale_root.core

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 快速启动的实际执行者：在子线程中顺序完成
 *   1. 二进制安装/校验（缺失或 force_install 时）
 *   2. 启动 tailscaled 守护进程（若未运行）
 *   3. tailscale up（可带 auth-key）
 *   4. 轮询等待 BackendState 进入 Running
 *
 * 全部结果写入 /data/local/tailscale/tailscaled.log，自动化方可通过读取该文件判断成败。
 */
class QuickStartService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running.compareAndSet(false, true)) {
            LogCollector.log("QuickStartService 已在执行，忽略重复启动")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val authKey = intent?.getStringExtra(QuickStartActivity.EXTRA_AUTHKEY)
        val useProxy = intent?.getBooleanExtra(QuickStartActivity.EXTRA_USE_PROXY, false) ?: false
        val forceInstall = intent?.getBooleanExtra(QuickStartActivity.EXTRA_FORCE_INSTALL, false) ?: false
        val waitMs = intent?.getIntExtra(QuickStartActivity.EXTRA_WAIT_MS, QuickStartActivity.DEFAULT_WAIT_MS)
            ?: QuickStartActivity.DEFAULT_WAIT_MS

        LogCollector.log(
            "QuickStartService 启动: authkey=${if (authKey.isNullOrBlank()) "无" else "已提供"}, " +
                "proxy=$useProxy, forceInstall=$forceInstall, waitMs=$waitMs"
        )

        Thread {
            try {
                runQuickStart(authKey, useProxy, forceInstall, waitMs)
            } catch (t: Throwable) {
                LogCollector.log("QuickStartService 异常: ${t.message}")
            } finally {
                running.set(false)
                stopSelf(startId)
            }
        }.start()

        return START_NOT_STICKY
    }

    private fun runQuickStart(authKey: String?, useProxy: Boolean, forceInstall: Boolean, waitMs: Int) {
        // 1. 日志文件就绪
        LogCollector.ensureReady()
        runCatching { LogCollector.autoCleanIfNeeded() }

        // 1.5 系统时间 / DNS 兜底（本机 RTC 不保电，时间可能回到 1970 导致 TLS 失败）
        SystemGuard.ensureSystemTime()
        SystemGuard.ensureUsableDns()

        // 2. 二进制安装（首次缺失时自动下载安装，强制时重装）
        val installed = BinaryInstaller.isInstalled()
        if (forceInstall || !installed) {
            LogCollector.log(if (installed) "开始重新安装 tailscale 二进制..." else "未检测到二进制，开始首次安装...")
            val result = UpdateManager.installOrUpdate(this, force = forceInstall)
            LogCollector.log("二进制处理结果: success=${result.success}, ${result.message}")
            if (!result.success) {
                LogCollector.log("QuickStart 终止：二进制不可用")
                return
            }
        } else {
            LogCollector.log("二进制已存在，跳过安装")
        }

        // 3. 启动守护进程（幂等：已运行则跳过）
        val daemonOk = if (DaemonManager.isRunning()) {
            LogCollector.log("tailscaled 已在运行，跳过启动")
            true
        } else {
            DaemonManager.startDaemon(this, useProxy)
        }
        if (!daemonOk) {
            LogCollector.log("QuickStart 终止：守护进程启动失败")
            return
        }

        // 4. 等 socket 就绪后执行 up（tailscaled 启动后才会创建 socket）
        waitForSocketReady()
        val upResult = DaemonManager.tailscaleUp(this, authKey)
        LogCollector.log("tailscale up: ${upResult.output.ifBlank { upResult.error }}", "app")

        // 5. 轮询等待 Running
        val online = waitForRunning(waitMs)
        LogCollector.log(
            if (online) "QuickStart 完成：BackendState=Running"
            else "⚠ QuickStart 结束但未在 ${waitMs}ms 内进入 Running（请查看日志）"
        )
    }

    /** 轮询 socket 文件出现（最多 10s），不阻塞后续 up */
    private fun waitForSocketReady() {
        val sock = BinaryInstaller.getTailscaleSockPath()
        var waited = 0
        while (waited < 10_000) {
            val r = RootShell.exec("[ -S $sock ] && echo READY")
            if (r.output.contains("READY")) return
            Thread.sleep(500)
            waited += 500
        }
        LogCollector.log("⚠ 等待 socket 就绪超时，继续尝试 up")
    }

    /** 轮询 BackendState=Running；遇到 NeedsLogin/NeedsMachineAuth 则提前返回失败 */
    private fun waitForRunning(maxWaitMs: Int): Boolean {
        var waited = 0
        while (waited < maxWaitMs) {
            try {
                val r = DaemonManager.getStatusJson()
                if (r.success) {
                    when (val state = JSONObject(r.output).optString("BackendState")) {
                        "Running" -> return true
                        "NeedsLogin", "NeedsMachineAuth" -> {
                            LogCollector.log("BackendState=$state，需要登录，停止等待")
                            return false
                        }
                        else -> Unit
                    }
                }
            } catch (_: Exception) {
                // socket 尚未就绪时 JSON 解析可能失败，忽略后重试
            }
            Thread.sleep(2_000)
            waited += 2_000
        }
        return false
    }

    companion object {
        private val running = AtomicBoolean(false)

        fun start(
            context: Context,
            authKey: String? = null,
            useProxy: Boolean = false,
            forceInstall: Boolean = false,
            waitMs: Int = QuickStartActivity.DEFAULT_WAIT_MS
        ) {
            val intent = Intent(context, QuickStartService::class.java).apply {
                putExtra(QuickStartActivity.EXTRA_AUTHKEY, authKey)
                putExtra(QuickStartActivity.EXTRA_USE_PROXY, useProxy)
                putExtra(QuickStartActivity.EXTRA_FORCE_INSTALL, forceInstall)
                putExtra(QuickStartActivity.EXTRA_WAIT_MS, waitMs)
            }
            context.startService(intent)
            LogCollector.log("已启动 QuickStartService")
        }
    }
}
