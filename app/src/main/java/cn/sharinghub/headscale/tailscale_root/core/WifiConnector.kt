package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.net.wifi.WifiManager
import android.preference.PreferenceManager
import androidx.core.content.edit
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * WiFi 连接辅助。
 *
 * 本机（Flyme）在 WiFi 重新打开后不会自动连接已保存网络，supplicant 会一直停在 SCANNING。
 *
 * 重要：**不能依赖 wpa_cli**。实测该 ROM 上从 root shell 调 wpa_cli，
 * status / list_networks / scan_results 全部返回空（控制接口不可用），
 * 之前"WiFi 长时间不生效 / 读不到已保存网络"就是这个原因。
 * 现在主路径全部走 [WifiManager]（系统服务，稳定），wpa_cli 仅作为可选补充。
 */
object WifiConnector {

    private const val SOCKET_DIR = "/data/misc/wifi/sockets"

    /** 设置里勾选的优先 WiFi 列表，按换行分隔（SSID 可能含逗号，所以不用逗号） */
    const val PREF_PREFERRED_SSIDS = "wifi_preferred_ssids"

    data class SavedNetwork(
        val id: Int,
        val ssid: String,
        val rssi: Int?,      // null 表示当前扫描不到
        val connected: Boolean
    )

    /**
     * 确保 WiFi 已连接到合适的目标网络（开机自启时调用）。
     *
     * 策略（按顺序）：
     *   1. 已连接且符合优先列表 → 直接成功
     *   2. WiFi 未打开 → 打开
     *   3. 轮询等待系统自动连接；期间每 8s 调一次 [WifiManager.reconnect]
     *   4. 超时后若 wpa_cli 控制接口可用，再尝试显式 select_network
     */
    fun ensureConnected(context: Context, timeoutMs: Long = 40_000): Boolean {
        val ctx = context.applicationContext
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        val preferred = getPreferredSsids(ctx)

        if (isConnected(ctx)) {
            val current = currentSsid(ctx)
            if (preferred.isEmpty() || current in preferred) {
                LogCollector.log("WiFi 已连接: $current")
                return true
            }
            LogCollector.log("当前连接 $current 不在优先列表，尝试切换")
        }

        if (!wm.isWifiEnabled) {
            LogCollector.log("WiFi 未开启，正在打开")
            runCatching { wm.isWifiEnabled = true }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastReconnect = 0L
        while (System.currentTimeMillis() < deadline) {
            if (isConnected(ctx)) {
                val current = currentSsid(ctx)
                if (preferred.isEmpty() || current in preferred) {
                    LogCollector.log("WiFi 已连接: $current")
                    return true
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastReconnect > 8_000) {
                // 系统级重连：不依赖 supplicant 控制接口
                runCatching { wm.reconnect() }
                lastReconnect = now
                LogCollector.log("WiFi 尚未连接，触发系统重连")
            }
            Thread.sleep(1_000)
        }

        // wpa_cli 兜底（仅在这个 ROM 恰好可用时生效）
        val iface = detectInterface()
        val saved = listSavedNetworks(iface)
        if (saved.isNotEmpty()) {
            val signals = scanSignals(iface)
            val visible = saved.mapNotNull { (ssid, id) ->
                signals[ssid]?.let { Candidate(id, ssid, it) }
            }
            val preferredVisible = visible.filter { preferred.isEmpty() || it.ssid in preferred }
            val pool = preferredVisible.ifEmpty { visible }
            val target = pool.maxByOrNull { it.rssi }
            if (target != null && target.ssid != currentSsid(ctx)) {
                LogCollector.log("wpa_cli 兜底选网: ${target.ssid} (id=${target.id})")
                wpaCli(iface, "select_network ${target.id}")
                if (waitForConnected(ctx, 10_000)) return true
            }
        }

        LogCollector.log("⚠ WiFi 连接超时")
        return isConnected(ctx)
    }

    fun isConnected(context: Context): Boolean {
        val wm = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        val info = wm.connectionInfo ?: return false
        return info.networkId != -1 && info.ipAddress != 0
    }

    fun currentSsid(context: Context): String {
        val wm = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val fromSystem = wm?.connectionInfo?.ssid
            ?.trim('"')
            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
        if (fromSystem != null) return fromSystem

        // 兜底：wpa_cli（少数 ROM 上 WifiManager 拿不到 SSID）
        val status = wpaCli(detectInterface(), "status")
        return status.lineSequence()
            .firstOrNull { it.startsWith("ssid=") }
            ?.substringAfter("ssid=")
            ?.trim()
            .orEmpty()
    }

    /** 读取已保存网络 + 当前扫描信号，供设置页展示。 */
    fun loadSavedNetworks(context: Context): List<SavedNetwork> {
        val ctx = context.applicationContext
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val iface = detectInterface()

        // 已保存网络：优先系统接口，其次 wpa_cli
        val saved = LinkedHashMap<String, Int>()
        @Suppress("DEPRECATION")
        wm?.configuredNetworks?.forEach { cfg ->
            val ssid = cfg.SSID?.trim('"').orEmpty()
            if (ssid.isNotEmpty()) saved[ssid] = cfg.networkId
        }
        if (saved.isEmpty()) saved.putAll(listSavedNetworks(iface))
        if (saved.isEmpty()) return emptyList()

        // 扫描信号：优先系统接口，其次 wpa_cli
        val signals = HashMap<String, Int>()
        @Suppress("DEPRECATION")
        wm?.scanResults?.forEach { result ->
            val ssid = result.SSID?.trim('"').orEmpty()
            if (ssid.isNotEmpty()) {
                val old = signals[ssid]
                if (old == null || result.level > old) signals[ssid] = result.level
            }
        }
        if (signals.isEmpty()) signals.putAll(scanSignals(iface))

        val current = currentSsid(ctx)
        return saved.map { (ssid, id) ->
            SavedNetwork(
                id = id,
                ssid = ssid,
                rssi = signals[ssid],
                connected = ssid == current
            )
        }.sortedWith(
            compareByDescending<SavedNetwork> { it.connected }
                .thenByDescending { it.rssi ?: Int.MIN_VALUE }
                .thenBy { it.ssid }
        )
    }

    fun getPreferredSsids(context: Context): List<String> =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_PREFERRED_SSIDS, "")
            .orEmpty()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun savePreferredSsids(context: Context, ssids: Collection<String>) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit { putString(PREF_PREFERRED_SSIDS, ssids.joinToString("\n")) }
    }

    private data class Candidate(val id: Int, val ssid: String, val rssi: Int)

    private fun waitForConnected(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isConnected(context)) return true
            Thread.sleep(1_000)
        }
        return isConnected(context)
    }

    /** WiFi 接口名一般为 wlan0，个别机型不同，先探测再回退。 */
    private fun detectInterface(): String {
        val res = RootShell.exec("ip link show 2>/dev/null | grep -o 'wlan[0-9]*' | head -n 1")
        return res.output.trim().ifBlank { "wlan0" }
    }

    private fun wpaCli(iface: String, cmd: String): String =
        RootShell.exec("wpa_cli -i $iface -p $SOCKET_DIR $cmd").output

    /** list_networks 输出：id \t ssid \t bssid \t flags */
    private fun listSavedNetworks(iface: String): Map<String, Int> {
        val result = LinkedHashMap<String, Int>()
        wpaCli(iface, "list_networks").lineSequence().drop(1).forEach { line ->
            val cols = line.split("\t")
            if (cols.size >= 2) {
                val id = cols[0].trim().toIntOrNull() ?: return@forEach
                val ssid = cols[1].trim()
                if (ssid.isNotEmpty()) result[ssid] = id
            }
        }
        return result
    }

    /** 扫描并返回「SSID → 最强信号」；scan_results 输出：bssid \t freq \t rssi \t flags \t ssid */
    private fun scanSignals(iface: String): Map<String, Int> {
        wpaCli(iface, "scan")
        Thread.sleep(3_000)

        val result = HashMap<String, Int>()
        wpaCli(iface, "scan_results").lineSequence().drop(1).forEach { line ->
            val cols = line.split("\t")
            if (cols.size >= 5) {
                val rssi = cols[2].trim().toIntOrNull() ?: return@forEach
                val ssid = cols[4].trim()
                if (ssid.isEmpty()) return@forEach
                val old = result[ssid]
                if (old == null || rssi > old) result[ssid] = rssi
            }
        }
        return result
    }
}
