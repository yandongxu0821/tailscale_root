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
                    // 等 DHCP 稳定一下再配路由
                    Thread.sleep(1_500)
                    GatewayManager.reconfigure(appContext, force = false)
                } catch (t: Throwable) {
                    LogCollector.log("WLAN 连接后配置路由异常: ${t.message}")
                }
            }.start()

            NetworkInfo.State.DISCONNECTED -> Thread {
                try {
                    val routeCheckV4 = RootShell.exec("ip route show")
                    if (routeCheckV4.output.contains("default via")) {
                        RootShell.exec("ip route delete default")
                    }
                    val routeCheckV6 = RootShell.exec("ip -6 route show")
                    if (routeCheckV6.output.contains("default via")) {
                        RootShell.exec("ip -6 route delete default")
                    }
                    LogCollector.log("WLAN 断开，已清理默认路由")
                } catch (t: Throwable) {
                    LogCollector.log("WLAN 断开清理路由异常: ${t.message}")
                }
            }.start()

            else -> Unit
        }
    }
}
