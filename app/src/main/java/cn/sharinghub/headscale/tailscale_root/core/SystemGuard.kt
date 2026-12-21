package cn.sharinghub.headscale.tailscale_root.core

import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 系统环境兜底修正。
 *
 * 针对本机（vivo Y51L / Flyme 5.1.1）的两个固有问题：
 *
 *  1. RTC 不保电，冷启动后系统时间会回到 1970 年。
 *     tailscaled 连接 controlplane 时 TLS 证书校验会报
 *     "certificate has expired or is not yet valid"，
 *     表现为一直连不上、BackendState 卡在 Starting。
 *  2. 之前把 DNS 设成了 Tailscale MagicDNS（100.100.100.100），
 *     一旦 tailscaled 没运行，这个 DNS 就是死的，
 *     导致 controlplane.tailscale.com 无法解析。
 *
 * 因此启动流程（BootService / QuickStartService）在拉起 tailscaled 之前，
 * 先调用这里的方法把时间和 DNS 修正到可用状态。
 */
object SystemGuard {

    private const val MIN_VALID_YEAR = 2020

    /** 公共 DNS，本机验证可用 */
    private const val FALLBACK_DNS1 = "223.5.5.5"
    private const val FALLBACK_DNS2 = "119.29.29.29"

    /** 取网络时间的候选地址（HTTP 明文，不依赖 TLS，避免因时间错误而失败） */
    private val TIME_ENDPOINTS = listOf(
        "http://www.baidu.com",
        "http://www.qq.com",
        "http://connect.rom.miui.com/generate_204"
    )

    /**
     * 系统时间是否有效（年份 >= 2020）。
     */
    fun isTimeValid(): Boolean {
        val year = RootShell.exec("date +%Y").output.trim().toIntOrNull() ?: 0
        return year >= MIN_VALID_YEAR
    }

    /**
     * 时间无效时，通过 HTTP 响应头的 Date 字段获取当前时间并用 root 写回系统。
     * 网络未就绪 / 取不到时间时静默跳过，不阻塞启动流程。
     *
     * @return true 表示时间有效（无需修正或修正成功）
     */
    fun ensureSystemTime(): Boolean {
        if (isTimeValid()) return true

        LogCollector.log("检测到系统时间异常（RTC 未保电），尝试联网校时...", "app")
        val epoch = fetchNetworkTime()
        if (epoch == null) {
            LogCollector.log("⚠ 获取网络时间失败，跳过校时", "app")
            return false
        }

        val stamp = SimpleDateFormat("yyyyMMdd.HHmmss", Locale.US).format(Date(epoch))
        RootShell.exec("date -s $stamp")
        val ok = isTimeValid()
        LogCollector.log(
            if (ok) "系统时间已校正为 $stamp" else "⚠ 校时失败（date -s $stamp）",
            "app"
        )
        return ok
    }

    /**
     * 从候选地址的 HTTP 响应头读取 Date，返回 epoch 毫秒。
     */
    private fun fetchNetworkTime(): Long? {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        for (url in TIME_ENDPOINTS) {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                conn.connect()
                val dateHeader = conn.getHeaderField("Date")
                conn.disconnect()
                if (!dateHeader.isNullOrBlank()) {
                    val parsed = format.parse(dateHeader)
                    if (parsed != null) return parsed.time
                }
            } catch (_: Exception) {
                // 换下一个地址
            }
        }
        return null
    }

    /**
     * DNS 兜底：若 net.dns1 指向 Tailscale MagicDNS（100.x）而守护进程并未运行，
     * 说明这个 DNS 不可用，改回公共 DNS，保证 controlplane 能被解析。
     */
    fun ensureUsableDns() {
        val dns1 = RootShell.exec("getprop net.dns1").output.trim()

        // 正常情况：DNS 有效，或 tailscaled 正在运行（MagicDNS 可用）
        if (dns1.isNotBlank() && !dns1.startsWith("100.")) return
        if (DaemonManager.isRunning()) return

        LogCollector.log("DNS 指向不可用的 $dns1，切换为公共 DNS", "app")
        RootShell.exec(
            listOf(
                "setprop net.dns1 $FALLBACK_DNS1",
                "setprop net.dns2 $FALLBACK_DNS2",
                "setprop net.wlan0.dns1 $FALLBACK_DNS1",
                "setprop net.wlan0.dns2 $FALLBACK_DNS2"
            )
        )
        val now = RootShell.exec("getprop net.dns1").output.trim()
        LogCollector.log("DNS 现在为 $now", "app")
    }
}
