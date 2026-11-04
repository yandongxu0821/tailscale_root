package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.net.wifi.WifiManager
import android.preference.PreferenceManager
import androidx.core.content.edit
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * WiFi 连接辅助。
 *
 * 本机（Flyme）在 WiFi 重新打开后不会自动连接已保存网络，supplicant 会一直停在 SCANNING，
 * 需要通过 wpa_cli 显式选择网络。
 *
 * 选网规则：
 *   1. 设置里指定了「优先网络」时，只在指定的网络里挑信号最强的；
 *   2. 指定的网络都不在范围内时，回退到全部已保存网络里信号最强的；
 *   3. 未指定优先网络时，直接选全部已保存网络里信号最强的。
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
     * 开机早期 wpa_supplicant 可能还没就绪，list_networks 为空，
     * 因此这里按超时轮询重试，而不是一次失败就放弃。
     */
    fun ensureConnected(context: Context, timeoutMs: Long = 40_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        val preferred = getPreferredSsids(context)
        var lastTarget: String? = null

        while (System.currentTimeMillis() < deadline) {
            val current = currentSsid(context)
            val connected = isConnected(context)

            if (connected) {
                if (preferred.isEmpty() || current in preferred) {
                    LogCollector.log("WiFi 已连接: $current")
                    return true
                }
                LogCollector.log("当前连接 $current 不在优先列表，尝试切换")
            }

            val iface = detectInterface()
            val saved = listSavedNetworks(iface)
            if (saved.isEmpty()) {
                LogCollector.log("WiFi 尚未就绪（读不到已保存网络），4s 后重试")
                Thread.sleep(4_000)
                continue
            }

            val signals = scanSignals(iface)
            val visible = saved.mapNotNull { (ssid, id) ->
                signals[ssid]?.let { Candidate(id, ssid, it) }
            }
            if (visible.isEmpty()) {
                LogCollector.log("已保存网络都不在范围内，稍后重试")
                Thread.sleep(3_000)
                continue
            }

            val preferredVisible = if (preferred.isEmpty()) emptyList()
            else visible.filter { it.ssid in preferred }
            if (preferred.isNotEmpty() && preferredVisible.isEmpty()) {
                LogCollector.log("⚠ 指定的优先网络都不在范围内，回退到信号最强的已保存网络")
            }

            val pool = preferredVisible.ifEmpty { visible }
            val target = pool.maxByOrNull { it.rssi } ?: continue

            if (connected && current == target.ssid) {
                LogCollector.log("已连接目标网络: ${target.ssid}")
                return true
            }

            if (target.ssid != lastTarget) {
                LogCollector.log("选择网络: ${target.ssid} (id=${target.id}, rssi=${target.rssi})")
                lastTarget = target.ssid
            }
            wpaCli(iface, "select_network ${target.id}")
            if (waitForConnected(context, 10_000)) {
                LogCollector.log("WiFi 已连接: ${target.ssid}")
                return true
            }
        }

        LogCollector.log("⚠ WiFi 连接超时")
        return isConnected(context)
    }

    fun isConnected(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = wm.connectionInfo ?: return false
        return info.networkId != -1 && info.ipAddress != 0
    }

    fun currentSsid(context: Context): String {
        // 优先用 wpa_cli（部分 ROM 的 WifiManager 会返回 <unknown ssid>）
        val status = wpaCli(detectInterface(), "status")
        val fromSupplicant = status.lineSequence()
            .firstOrNull { it.startsWith("ssid=") }
            ?.substringAfter("ssid=")
            ?.trim()
            .orEmpty()
        if (fromSupplicant.isNotEmpty()) return fromSupplicant

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return wm.connectionInfo?.ssid?.trim('"').orEmpty()
    }

    /** 读取已保存网络 + 当前扫描信号，供设置页展示。 */
    fun loadSavedNetworks(context: Context): List<SavedNetwork> {
        val iface = detectInterface()
        val saved = listSavedNetworks(iface)
        if (saved.isEmpty()) return emptyList()

        val signals = scanSignals(iface)
        val current = currentSsid(context)
        return saved.map { (ssid, id) ->
            SavedNetwork(
                id = id,
                ssid = ssid,
                rssi = signals[ssid],
                connected = ssid == current
            )
        }.sortedWith(compareByDescending<SavedNetwork> { it.connected }
            .thenByDescending { it.rssi ?: Int.MIN_VALUE }
            .thenBy { it.ssid })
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
