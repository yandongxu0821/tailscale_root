package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.net.wifi.WifiManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 默认网关/路由配置的可复用逻辑。
 *
 * 被三处调用：
 *   1. WifiChangeReceiver 收到广播时
 *   2. NetworkFragment 用户点手动刷新按钮时
 *   3. BootReceiver 开机自启时
 */
object GatewayManager {

    private const val EXPECTED_INTERFACE = "wlan0"

    data class ReconfigureResult(
        val gatewayIpv4: String = "",
        val successV4: Boolean = false,
        val successV6: Boolean? = null, // null = 没有 IPv6
        val detail: String = ""
    )

    /**
     * 从系统 DHCP 获取 IPv4/IPv6 网关，配置/替换默认路由。
     *
     * @param context 用于拿到 WifiManager
     * @param force   true 时无论当前路由是否正确都强制重配（手动触发场景）
     */
    fun reconfigure(context: Context, force: Boolean = false): ReconfigureResult {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val dhcpInfo = wifiManager.dhcpInfo
        val wifiInfo = wifiManager.connectionInfo

        val gatewayIpv4 = formatIp(dhcpInfo.gateway)
        val localIp = formatIp(wifiInfo.ipAddress)
        LogCollector.log(
            "网关配置: IPv4=$localIp, GWv4=$gatewayIpv4, force=$force"
        )

        val resultV4 = configureIpv4(gatewayIpv4, force)
        val resultV6 = configureIpv6(force)

        return ReconfigureResult(
            gatewayIpv4 = gatewayIpv4,
            successV4 = resultV4,
            successV6 = resultV6,
            detail = buildDetail(gatewayIpv4, resultV4, resultV6)
        )
    }

    private fun configureIpv4(gatewayIpv4: String, force: Boolean): Boolean {
        // 保护：DHCP 还没拿到有效网关时（0.0.0.0 / 空），绝不能动现有路由，
        // 否则会先把默认路由删掉、再加失败 —— 直接把网络搞断。
        if (gatewayIpv4.isBlank() || gatewayIpv4 == "0.0.0.0") {
            LogCollector.log("⚠ IPv4 网关无效($gatewayIpv4)，跳过路由配置")
            return false
        }

        val routeCheck = RootShell.exec("ip route show")
        val current = routeCheck.output.lines().filter { it.startsWith("default") }

        val match = current.any { it.contains("via $gatewayIpv4") && it.contains("dev $EXPECTED_INTERFACE") }

        if (!force && match && current.isNotEmpty()) {
            LogCollector.log("IPv4 默认路由已正确: default via $gatewayIpv4 dev $EXPECTED_INTERFACE")
            return true
        }

        // 用 replace 原子替换（不存在则新增），避免 delete+add 之间的断网窗口
        val res = RootShell.exec("ip route replace default via $gatewayIpv4 dev $EXPECTED_INTERFACE")
        if (res.success) LogCollector.log("IPv4 默认路由已设置: via $gatewayIpv4 dev $EXPECTED_INTERFACE（replace）")
        else LogCollector.log("IPv4 默认路由配置失败: ${res.output.ifBlank { res.error }}")
        return res.success
    }

    private fun configureIpv6(force: Boolean): Boolean? {
        val v6AddrCheck = RootShell.exec("ip -6 addr show dev $EXPECTED_INTERFACE")
        if (!v6AddrCheck.output.contains("inet6 ")) {
            LogCollector.log("未检测到 IPv6 地址，跳过 IPv6")
            return null
        }

        val neighCheck = RootShell.exec("ip -6 neigh show dev $EXPECTED_INTERFACE")
        val gwV6 = neighCheck.output.lines().firstNotNullOfOrNull { line ->
            if (line.contains("router")) line.substringBefore(" ").trim() else null
        }
        if (gwV6.isNullOrEmpty()) {
            LogCollector.log("⚠ 未能识别 IPv6 网关，跳过 IPv6 路由配置")
            return false
        }

        val routeCheck = RootShell.exec("ip -6 route show")
        val current = routeCheck.output.lines().filter { it.startsWith("default") }
        val match = current.any { it.contains("via $gwV6") && it.contains("dev $EXPECTED_INTERFACE") }

        if (!force && match && current.isNotEmpty()) {
            LogCollector.log("IPv6 默认路由已正确: default via $gwV6 dev $EXPECTED_INTERFACE")
            return true
        }

        val cmds = mutableListOf<String>()
        // 同样用 replace 原子设置，避免断网窗口
        cmds.add("ip -6 route replace default via $gwV6 dev $EXPECTED_INTERFACE")

        val res = RootShell.exec(cmds)
        if (res.success) LogCollector.log("IPv6 默认路由${if (current.isEmpty()) "添加" else "替换"}成功")
        else LogCollector.log("IPv6 默认路由配置失败: ${res.output.ifBlank { res.error }}")
        return res.success
    }

    private fun buildDetail(gw: String, v4: Boolean, v6: Boolean?): String {
        val parts = mutableListOf<String>()
        parts += if (v4) "IPv4 路由 OK ($gw)" else "IPv4 路由失败"
        parts += when (v6) {
            null -> "IPv6 跳过"
            true -> "IPv6 路由 OK"
            false -> "IPv6 未配置"
        }
        return parts.joinToString("；")
    }

    private fun formatIp(ip: Int): String =
        "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
}
