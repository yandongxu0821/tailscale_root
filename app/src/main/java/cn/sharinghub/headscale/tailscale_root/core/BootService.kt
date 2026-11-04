package cn.sharinghub.headscale.tailscale_root.core

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 开机自启实际执行者。
 *
 * 为什么用 Service 而不是 BroadcastReceiver 里 Handler.postDelayed：
 * BroadcastReceiver.onReceive 返回后，进程随时可能被系统杀死，postDelayed 的 Runnable 永远不会执行。
 * Service 可以在后台持续运行到任务完成，保证自启逻辑可靠执行。
 *
 * 全部逻辑在子线程执行，避免阻塞主线程。
 */
class BootService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 开机广播 + root 钩子可能同时触发，任务只执行一次
        if (!running.compareAndSet(false, true)) {
            LogCollector.log("BootService 已在执行，忽略重复启动")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val wantWifi = intent?.getBooleanExtra(EXTRA_WANT_WIFI, false) ?: false
        val wantGw = intent?.getBooleanExtra(EXTRA_WANT_GW, false) ?: false
        val wantDaemon = intent?.getBooleanExtra(EXTRA_WANT_DAEMON, false) ?: false
        val wantTailscale = intent?.getBooleanExtra(EXTRA_WANT_TAILSCALE, false) ?: false
        val useProxy = intent?.getBooleanExtra(EXTRA_USE_PROXY, false) ?: false

        LogCollector.log(
            "BootService 启动: wifi=$wantWifi, gateway=$wantGw, daemon=$wantDaemon, up=$wantTailscale, proxy=$useProxy"
        )

        Thread {
            try {
                runBootTasks(wantWifi, wantGw, wantDaemon, wantTailscale, useProxy)
            } catch (t: Throwable) {
                LogCollector.log("BootService 异常: ${t.message}")
            } finally {
                running.set(false)
                stopSelf(startId)
            }
        }.start()

        return START_NOT_STICKY
    }

    private fun runBootTasks(
        wantWifi: Boolean,
        wantGw: Boolean,
        wantDaemon: Boolean,
        wantTailscale: Boolean,
        useProxy: Boolean
    ) {
        // 给系统 WiFi 服务和 DHCP 留时间
        LogCollector.log("等待 15s 让系统服务就绪...")
        Thread.sleep(15_000)

        // 先拉起守护进程：它不依赖网络，避免 WiFi 慢/失败时守护进程也起不来
        var daemonOk = false
        if (wantDaemon) {
            daemonOk = DaemonManager.startDaemon(this, useProxy)
            LogCollector.log(if (daemonOk) "守护进程自启成功" else "守护进程自启失败")
        }

        var wifiOk = false
        if (wantWifi) {
            disableAirplaneModeIfNeeded()
            enableWifi()
            wifiOk = WifiConnector.ensureConnected(this)
        }

        if (wantGw) {
            // 等 DHCP 分配完成再改路由
            if (wifiOk) Thread.sleep(3_000)
            GatewayManager.reconfigure(this, force = true)
        }

        if (daemonOk && wantTailscale && (wifiOk || !wantWifi)) {
            // 等 tailscaled 就绪且网络可用再 up
            Thread.sleep(5_000)
            val res = DaemonManager.tailscaleUp()
            LogCollector.log("tailscale up: ${res.output.ifBlank { res.error }}")
        }

        LogCollector.log("BootService 执行完毕")
    }

    /**
     * 飞行模式会抑制 WiFi 射频：开关显示已开启，但扫描不到任何热点。
     * 开启自动 WiFi 的场景下需要先关闭飞行模式。
     */
    private fun disableAirplaneModeIfNeeded() {
        val current = RootShell.exec("settings get global airplane_mode_on").output.trim()
        if (current != "1") return

        LogCollector.log("检测到飞行模式开启，正在关闭")
        RootShell.exec(
            listOf(
                "settings put global airplane_mode_on 0",
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false"
            )
        )
        Thread.sleep(2_000)
        LogCollector.log("飞行模式已关闭")
    }

    /**
     * root 下优先用 svc wifi enable，比 WifiManager.setWifiEnabled 更可靠（部分 ROM 上后者返回 false）。
     */
    private fun enableWifi() {
        runCatching {
            val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager

            // 1. root 方式（幂等：即使显示已开启也执行一次，确保退出飞行模式后射频真正恢复）
            val svcResult = RootShell.exec("svc wifi enable")
            if (svcResult.success) {
                LogCollector.log("svc wifi enable 执行成功")
                // 再确认一下状态
                Thread.sleep(1500)
                if (wm.isWifiEnabled) {
                    LogCollector.log("WiFi 已启用（svc）")
                    return
                }
            } else {
                LogCollector.log("⚠ svc wifi enable 失败: ${svcResult.output.ifBlank { svcResult.error }}")
            }

            // 2. settings put global
            val settingsResult = RootShell.exec("settings put global wifi_on 1")
            LogCollector.log("settings put global wifi_on 1: success=${settingsResult.success}")

            // 3. 回退到 WifiManager
            @Suppress("DEPRECATION")
            val managerOk = wm.setWifiEnabled(true)
            LogCollector.log("WifiManager.setWifiEnabled 返回: $managerOk")

            Thread.sleep(1500)
            LogCollector.log("WiFi 最终状态: ${wm.isWifiEnabled}")
        }.onFailure {
            LogCollector.log("⚠ 启用 WiFi 失败: ${it.message}")
        }
    }

    companion object {
        const val EXTRA_WANT_WIFI = "want_wifi"
        const val EXTRA_WANT_GW = "want_gw"
        const val EXTRA_WANT_DAEMON = "want_daemon"
        const val EXTRA_WANT_TAILSCALE = "want_tailscale"
        const val EXTRA_USE_PROXY = "use_proxy"

        private val running = AtomicBoolean(false)

        /**
         * 读取设置中的自启开关并启动服务。
         * 开机广播（BootReceiver）与 root 钩子（BootActivity）都走这里，避免逻辑重复。
         */
        fun startFromPrefs(context: Context) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            val wantWifi = prefs.getBoolean("auto_enable_wifi", false)
            val wantGw = prefs.getBoolean("auto_config_gateway", false)
            val wantDaemon = prefs.getBoolean("auto_start_daemon", false)
            val wantTailscale = prefs.getBoolean("auto_start_tailscale", false)
            val useProxy = prefs.getBoolean("use_proxy", false)

            LogCollector.log(
                "开机自启: wifi=$wantWifi, gateway=$wantGw, daemon=$wantDaemon, up=$wantTailscale"
            )

            if (!wantWifi && !wantGw && !wantDaemon && !wantTailscale) {
                LogCollector.log("没有启用任何自启项，跳过")
                return
            }

            context.startService(Intent(context, BootService::class.java).apply {
                putExtra(EXTRA_WANT_WIFI, wantWifi)
                putExtra(EXTRA_WANT_GW, wantGw)
                putExtra(EXTRA_WANT_DAEMON, wantDaemon)
                putExtra(EXTRA_WANT_TAILSCALE, wantTailscale)
                putExtra(EXTRA_USE_PROXY, useProxy)
            })
            LogCollector.log("已启动 BootService")
        }

        fun start(
            context: Context,
            wantWifi: Boolean,
            wantGw: Boolean,
            wantDaemon: Boolean,
            wantTailscale: Boolean,
            useProxy: Boolean
        ) {
            val intent = Intent(context, BootService::class.java).apply {
                putExtra(EXTRA_WANT_WIFI, wantWifi)
                putExtra(EXTRA_WANT_GW, wantGw)
                putExtra(EXTRA_WANT_DAEMON, wantDaemon)
                putExtra(EXTRA_WANT_TAILSCALE, wantTailscale)
                putExtra(EXTRA_USE_PROXY, useProxy)
            }
            context.startService(intent)
        }
    }
}
