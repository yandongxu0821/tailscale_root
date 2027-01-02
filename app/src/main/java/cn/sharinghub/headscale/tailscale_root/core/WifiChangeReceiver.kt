package cn.sharinghub.headscale.tailscale_root.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.util.Log
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * WiFi 状态变化监听：连上后自动配置默认路由，断开后清理。
 *
 * 注意：onReceive 运行在主线程，**绝对不能**在这里直接执行 root 命令
 * （开机时主线程繁忙，会导致配置长时间不生效，甚至 ANR）。
 * 所有实际工作放到独立的后台线程。
 */
class WifiChangeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WifiChangeReceiver"
        private var lastDetailedState: NetworkInfo.DetailedState? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WifiManager.NETWORK_STATE_CHANGED_ACTION) return

        val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO) ?: return
        val appContext = context.applicationContext
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiInfo = wifiManager.connectionInfo

        val state = networkInfo.state
        val detailed = networkInfo.detailedState

        if (detailed != lastDetailedState) {
            lastDetailedState = detailed
            // onReceive 同步路径内禁止 su（BroadcastQueue deadline 约束），改 logcat
            Log.d(TAG, "WLAN 状态变化: state=$state, detailed=$detailed, ssid=${wifiInfo.ssid}")
        }

        when (state) {
            NetworkInfo.State.CONNECTED -> Thread {
                try {
                    if (!GatewayManager.shouldAutoConfigure(appContext)) {
                        LogCollector.log("自动配置默认路由已关闭，跳过 WLAN 连接后的路由配置")
                        return@Thread
                    }
                    // 等 DHCP 稳定一下再配路由
                    Thread.sleep(1_500)
                    GatewayManager.reconfigure(appContext, force = false)
                } catch (t: Throwable) {
                    LogCollector.log("WLAN 连接后配置路由异常: ${t.message}")
                }
            }.start()

            NetworkInfo.State.DISCONNECTED -> Thread {
                try {
                    if (!GatewayManager.isAutoEnabled(appContext)) {
                        LogCollector.log("自动配置默认路由已关闭，跳过 WLAN 断开后的路由清理")
                        return@Thread
                    }
                    // 只清理挂在 WiFi 网卡上的默认路由；
                    // bt-pan / eth0 / rmnet_data0 等其它上网通道不能动，否则会直接断网。
                    val v4Devs = wifiDefaultRouteDevs("ip route show default")
                    v4Devs.forEach { RootShell.exec("ip route delete default dev $it") }

                    val v6Devs = wifiDefaultRouteDevs("ip -6 route show default")
                    v6Devs.forEach { RootShell.exec("ip -6 route delete default dev $it") }

                    if (v4Devs.isNotEmpty() || v6Devs.isNotEmpty()) {
                        LogCollector.log("WLAN 断开，已清理默认路由 dev=${(v4Devs + v6Devs).distinct()}")
                    }
                } catch (t: Throwable) {
                    LogCollector.log("WLAN 断开清理路由异常: ${t.message}")
                }
            }.start()

            else -> Unit
        }
    }

    /** 从路由表里挑出挂在 wlan* 网卡上的默认路由，返回对应网卡名。 */
    private fun wifiDefaultRouteDevs(cmd: String): List<String> =
        RootShell.exec(cmd).output.lines()
            .filter { it.startsWith("default") }
            .mapNotNull { line ->
                Regex("\\bdev\\s+(\\S+)").find(line)?.groupValues?.get(1)
            }
            .filter { it.startsWith("wlan") }
            .distinct()
}
