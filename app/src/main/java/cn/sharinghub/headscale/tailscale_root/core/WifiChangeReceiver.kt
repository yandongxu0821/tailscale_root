package cn.sharinghub.headscale.tailscale_root.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

class WifiChangeReceiver : BroadcastReceiver() {

    companion object {
        private var lastDetailedState: NetworkInfo.DetailedState? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WifiManager.NETWORK_STATE_CHANGED_ACTION) return

        val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO) ?: return
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiInfo = wifiManager.connectionInfo

        val state = networkInfo.state
        val detailed = networkInfo.detailedState

        if (detailed != lastDetailedState) {
            lastDetailedState = detailed
            LogCollector.log("WLAN 状态变化: state=$state, detailed=$detailed, ssid=${wifiInfo.ssid}")
        }

        if (state == NetworkInfo.State.CONNECTED) {
            // 等 DHCP 稳定一下再配路由
            Handler(Looper.getMainLooper()).postDelayed({
                GatewayManager.reconfigure(context, force = false)
            }, 1500)
        } else if (state == NetworkInfo.State.DISCONNECTED) {
            Handler(Looper.getMainLooper()).post {
                val routeCheckV4 = RootShell.exec("ip route show")
                if (routeCheckV4.output.contains("default via")) {
                    RootShell.exec("ip route delete default")
                }
                val routeCheckV6 = RootShell.exec("ip -6 route show")
                if (routeCheckV6.output.contains("default via")) {
                    RootShell.exec("ip -6 route delete default")
                }
                LogCollector.log("WLAN 断开，已清理默认路由")
            }
        }
    }
}
