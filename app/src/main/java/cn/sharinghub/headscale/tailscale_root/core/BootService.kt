package cn.sharinghub.headscale.tailscale_root.core

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.preference.PreferenceManager
import android.util.Log
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 开机自启实际执行者（方案 X 重写版）。
 *
 * 关键改动（对照 tailscale-root-analysis 文档 §方案 A + §方案 E）：
 *   1. 顺序翻转：先等 WiFi/DNS 就绪，再起 tailscaled，最后 tailscale up。
 *      原顺序（先启 daemon 再等 WiFi）导致 tailscaled 启动时拿不到 DNS，
 *      连接 controlplane 卡住后不再重试 —— 表现为 offline。
 *   2. 主动轮询替换盲等 sleep：
 *      - waitForWifiAndDns() 轮询 DHCP IP + DNS 有值 + ping controlplane 成功，
 *        最多 60s（比固定 sleep 15s 更可靠）
 *      - waitForSocketReady() 轮询 tailscaled.sock 出现，最多 10s
 *      - waitForBackendRunning() 轮询 BackendState=Running，最多 30s
 *   3. 全部逻辑在子线程执行 + PersistentSu 已由 Application 预热，
 *      整条链路不产生 NativeAccess 广播泄漏。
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
        // ── 阶段 1：先让系统 WiFi/DHCP/DNS 就绪（方案 E 核心）─────────────
        //
        // 不管用户开不开 auto_enable_wifi，都要确保 DNS 真能用再启 tailscaled。
        // 原因：tailscaled 一启动就尝试连接 controlplane，DNS 不可用时会卡住，
        // 即使后续 DNS 恢复它也不会主动重连（文档 §问题 2）。
        LogCollector.log("BootService: 等待系统网络就绪...")
        LogCollector.autoCleanIfNeeded()

        // ── 阶段 1：WiFi → DNS 修正 → 连通性探测（带重试）─────────────────
        //
        // 关键修复：
        //  1. SystemGuard.ensureUsableDns() 挪到探测之前 —— 否则 DNS 若是残留的
        //     100.x（tailscaled 未运行时的 MagicDNS），任何域名探测都会失败，
        //     白白空转 60s。
        //  2. 用 ping 公共 IP（不依赖 DNS）判断连通性。
        //  3. 整个过程最多重试 MAX_NET_ATTEMPTS 次，避免"开机时 WiFi 起得慢
        //     就永久不生效"。
        var netReady = false
        var attempt = 0
        while (attempt < MAX_NET_ATTEMPTS && !netReady) {
            attempt++
            if (wantWifi) {
                if (attempt == 1) {
                    disableAirplaneModeIfNeeded()
                    enableWifi()
                } else {
                    // 重试时再确认一次 WiFi 开关（可能被系统/用户关掉）
                    enableWifi()
                }
                WifiConnector.ensureConnected(this, timeoutMs = 25_000L)
            }

            SystemGuard.ensureUsableDns()
            netReady = waitForWifiAndDns(maxWaitMs = 30_000L)

            if (!netReady) {
                LogCollector.log("⚠ 第 $attempt/$MAX_NET_ATTEMPTS 次网络未就绪，10s 后重试")
                Thread.sleep(10_000)
            }
        }
        LogCollector.log(if (netReady) "系统网络/连通性就绪" else "⚠ 网络仍不可用，继续执行后续步骤")

        // ── 阶段 1.5：系统时间兜底 ────────────────────────────────────────
        // 本机 RTC 不保电，冷启动后常回到 1970，TLS 证书校验必失败。
        SystemGuard.ensureSystemTime()
        SystemGuard.ensureUsableDns()

        // ── 阶段 2：网关路由（改路由也需要网络先可用）───────────────────────
        if (wantGw) {
            LogCollector.log("BootService: 配置网关路由")
            GatewayManager.reconfigure(this, force = true)
        }

        // ── 阶段 2.5：恢复 IPv4/IPv6 转发开关 ──────────────────────────────
        // sysctl 的转发开关重启后会回到默认值，这里按用户上次在设置页的选择恢复，
        // 否则 tailscaled 作为出口/子网路由节点时会因未开转发而失效。
        applyForwardingPrefs()

        // ── 阶段 3：启 tailscaled 守护进程 ─────────────────────────────────
        var daemonOk = false
        if (wantDaemon) {
            daemonOk = DaemonManager.startDaemon(this, useProxy)
            LogCollector.log(if (daemonOk) "守护进程自启成功" else "守护进程自启失败")
            if (daemonOk) {
                waitForSocketReady(maxWaitMs = 10_000L)
            }
        }

        // ── 阶段 4：tailscale up + 等 BackendState=Running ────────────────
        if (daemonOk && wantTailscale) {
            val res = DaemonManager.tailscaleUp(this)
            LogCollector.log("tailscale up: ${res.output.ifBlank { res.error }}", "app")
            val running = waitForBackendRunning(maxWaitMs = 30_000L)
            LogCollector.log(
                if (running) "BackendState=Running" else "⚠ 未进入 Running（请查看日志）",
                "app"
            )
        }

        LogCollector.log("BootService 执行完毕")
    }

    // ────────────────────────────────────────────────────────────────────
    // 主动轮询工具方法（替代盲等 sleep）
    // ────────────────────────────────────────────────────────────────────

    /**
     * 按设置页保存的开关恢复 IPv4/IPv6 转发。
     * 只在用户显式操作过（prefs 里存在对应键）时写入，避免覆盖系统默认策略。
     */
    private fun applyForwardingPrefs() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        if (prefs.contains(PREF_FORWARD_IPV4)) {
            val on = prefs.getBoolean(PREF_FORWARD_IPV4, false)
            RootShell.exec("sysctl -w net.ipv4.ip_forward=${if (on) 1 else 0}")
            LogCollector.log("恢复 IPv4 转发：${if (on) "开启" else "关闭"}")
        }
        if (prefs.contains(PREF_FORWARD_IPV6)) {
            val on = prefs.getBoolean(PREF_FORWARD_IPV6, false)
            RootShell.exec("sysctl -w net.ipv6.conf.all.forwarding=${if (on) 1 else 0}")
            LogCollector.log("恢复 IPv6 转发：${if (on) "开启" else "关闭"}")
        }
    }

    /**
     * 轮询等待上网网卡拿到 IPv4 且公网连通（ping 223.5.5.5，不依赖 DNS）。
     * 网卡由 [GatewayManager.resolveInterface] 决定（用户指定的优先，否则按
     * 有线 > WiFi > 蓝牙共享 > 蜂窝 的优先级），不再写死 wlan0。最多等 maxWaitMs。
     */
    private fun waitForWifiAndDns(maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            // 1. 是否有可用网卡且已拿到 IPv4
            val iface = GatewayManager.resolveInterface(this)
            if (iface == null) {
                Thread.sleep(3_000)
                continue
            }

            // 2. 公网连通性（用 IP，避免 DNS 影响）
            val ping = RootShell.exec("ping -c1 -W2 223.5.5.5 >/dev/null 2>&1 && echo OK")
            if (ping.output.contains("OK")) return true

            // 只有 IPv6 的网络：ICMPv4 必然不通，不能因此卡住开机流程
            if (iface.ipv4.isEmpty()) {
                LogCollector.log("${iface.name} 仅提供 IPv6，跳过 IPv4 连通性等待")
                return true
            }
            LogCollector.log("${iface.name} 已有 IP(${iface.ipv4})，但公网暂不可达，继续等待")
            Thread.sleep(3_000)
        }
        return false
    }

    /** 轮询 tailscaled.sock 文件出现，最多 maxWaitMs。 */
    private fun waitForSocketReady(maxWaitMs: Long): Boolean {
        val sock = BinaryInstaller.getTailscaleSockPath()
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val r = RootShell.exec("[ -S $sock ] && echo READY")
            if (r.output.contains("READY")) return true
            Thread.sleep(500)
        }
        LogCollector.log("⚠ 等待 tailscaled socket 超时")
        return false
    }

    /** 轮询 status --json 的 BackendState=Running；遇到 NeedsLogin/NeedsMachineAuth 提前返回 false。 */
    private fun waitForBackendRunning(maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            try {
                val r = DaemonManager.getStatusJson()
                if (r.success) {
                    when (val state = JSONObject(r.output).optString("BackendState")) {
                        "Running" -> return true
                        "NeedsLogin", "NeedsMachineAuth" -> {
                            LogCollector.log("BackendState=$state，需要登录，停止等待")
                            return false
                        }
                        else -> {
                            LogCollector.log("BackendState=$state，继续等待")
                        }
                    }
                }
            } catch (_: Exception) { /* socket 尚未就绪时 JSON 解析失败，忽略 */ }
            Thread.sleep(2_000)
        }
        return false
    }

    // ────────────────────────────────────────────────────────────────────
    // 原有的 WiFi / 飞行模式处理（原样保留）
    // ────────────────────────────────────────────────────────────────────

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

    private fun enableWifi() {
        runCatching {
            val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager

            val svcResult = RootShell.exec("svc wifi enable")
            if (svcResult.success) {
                LogCollector.log("svc wifi enable 执行成功")
                Thread.sleep(1500)
                if (wm.isWifiEnabled) {
                    LogCollector.log("WiFi 已启用（svc）")
                    return
                }
            } else {
                LogCollector.log("⚠ svc wifi enable 失败: ${svcResult.output.ifBlank { svcResult.error }}")
            }

            val settingsResult = RootShell.exec("settings put global wifi_on 1")
            LogCollector.log("settings put global wifi_on 1: success=${settingsResult.success}")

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
        private const val TAG = "BootService"

        const val EXTRA_WANT_WIFI = "want_wifi"
        const val EXTRA_WANT_GW = "want_gw"
        const val EXTRA_WANT_DAEMON = "want_daemon"
        const val EXTRA_WANT_TAILSCALE = "want_tailscale"
        const val EXTRA_USE_PROXY = "use_proxy"

        /** 设置页「启用 IPv4/IPv6 转发」开关的持久化键（sysctl 重启后不保留，需要开机恢复） */
        const val PREF_FORWARD_IPV4 = "forward_ipv4_enabled"
        const val PREF_FORWARD_IPV6 = "forward_ipv6_enabled"

        /** 网络就绪的最大重试次数（开机时 WiFi/DHCP 起得慢时兜底） */
        private const val MAX_NET_ATTEMPTS = 3

        private val running = AtomicBoolean(false)

        /**
         * 读取设置中的自启开关并启动服务。
         * 开机广播（BootReceiver）与 root 钩子（BootActivity）都走这里，避免逻辑重复。
         */
        fun startFromPrefs(context: Context) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            val wantWifi = prefs.getBoolean("auto_enable_wifi", false)
            // 总开关关闭且没有手动锁定时不碰路由表
            val wantGw = GatewayManager.shouldAutoConfigure(context)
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
