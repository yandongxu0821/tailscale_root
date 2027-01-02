package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.preference.PreferenceManager
import androidx.core.content.edit
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 默认网关/路由配置的可复用逻辑。
 *
 * 被三处调用：
 *   1. WifiChangeReceiver 收到广播时
 *   2. BootService 开机自启时
 *   3. SettingsFragment 手动刷新/应用网关时
 *
 * 网卡不写死 wlan0：通过 [allInterfaces] 识别当前所有可用网卡
 * （bt-pan / rndis0 / usb0 / eth0 / wlan0 / rmnet_data0 …），由 [resolveInterface] 决定优先网卡。
 *
 * 多网卡环境只操作 main 表：给每块网卡各写一条 `default via <gw> dev <iface> metric <m>`，
 * 优先网卡 metric 最小。**不新建路由表、不加 ip rule** —— Android 的 per-netId 表与规则
 * 由 netd 维护（root 进程按 `uidrange 0-0 lookup main` 落在 main 表），我们只补 main 表的默认路由，
 * tailscale 自己的 table 52 / fwmark 机制完全不碰。
 *
 * 手动填写的网关会被"锁定"（[applyManualGateway] 写 prefs）：
 * 之后无论是 WiFi 重连广播、开机自启还是设置页回到前台，都不会用 DHCP 网关覆盖它，
 * 只有用户点"获取网关"（[releaseManualGateway]）才解除锁定。
 */
object GatewayManager {

    private const val PREF_MANUAL_GATEWAY = "gateway_manual_ip"
    private const val PREF_MANUAL_LOCKED = "gateway_manual_locked"
    private const val PREF_INTERFACE = "gateway_interface"
    private const val PREF_AUTO_ENABLED = "gateway_auto_enabled"

    /**
     * 本应用写入默认路由使用的 metric 区间：`METRIC_BASE` 起，最多 [METRIC_RANGE] 条。
     * 只用这个区间说明"是我们加的"，清理时不会误删系统/netd 的路由。
     */
    private const val METRIC_BASE = 100
    private const val METRIC_RANGE = 100

    private const val PREF_LAST_GATEWAY_PREFIX = "gateway_last_"

    /**
     * 多网卡并存时的默认优先级：有线 > WiFi > 蓝牙共享 > 蜂窝。
     *
     * USB/RNDIS 共享在系统里同样以以太网形式出现，归入有线一档。
     * 用户在设置里手动指定网卡后，该优先级只用于"自动"模式。
     */
    private val INTERFACE_PRIORITY = listOf(
        "eth0", "eth1", "rndis0", "usb0",
        "wlan0", "wlan1",
        "bt-pan",
        "rmnet_data0", "rmnet0"
    )

    /** 非上网用途的虚拟网卡前缀，识别时跳过 */
    private val SKIP_PREFIXES = listOf("tun", "tailscale", "dummy", "ip6tnl", "sit", "gre")

    data class InterfaceInfo(val name: String, val ipv4: String, val prefixLen: Int) {
        /** 展示用地址：只有 IPv6 的网卡没有 v4 前缀可显示 */
        fun addressLabel(): String = if (ipv4.isEmpty()) "仅 IPv6" else "$ipv4/$prefixLen"
    }

    /** 手动网关校验结果 */
    data class GatewayCheck(
        val ok: Boolean,
        val reason: String = "",
        val interfaceName: String = ""
    )

    data class ReconfigureResult(
        val gatewayIpv4: String = "",
        val successV4: Boolean = false,
        val successV6: Boolean? = null, // null = 没有 IPv6
        val detail: String = "",
        val interfaceName: String = "",
        val manual: Boolean = false
    )

    // ────────────────────────────────────────────────────────────────────
    // 手动网关：校验 / 应用（锁定）/ 查询 / 解锁
    // ────────────────────────────────────────────────────────────────────

    /** 当前被锁定的手动网关；未锁定或值非法时返回 null。 */
    fun lockedGateway(context: Context): String? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        if (!prefs.getBoolean(PREF_MANUAL_LOCKED, false)) return null
        val ip = prefs.getString(PREF_MANUAL_GATEWAY, "").orEmpty().trim()
        return ip.takeIf { Ipv4.isValid(it) }
    }

    /** 解除锁定（"获取网关"按钮），此后重新以 DHCP/现有路由的网关为准。 */
    fun releaseManualGateway(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit {
            remove(PREF_MANUAL_GATEWAY)
            putBoolean(PREF_MANUAL_LOCKED, false)
        }
    }

    /**
     * 校验手动填写的网关：
     *   1. 必须是合法 IPv4 字面量，且不是 0.0.0.0 / 255.255.255.255
     *   2. 必须能识别出可用的 IPv4 网卡（wlan0 / bt-pan / eth0 / rmnet_data0 …）
     *   3. 不能等于网卡自身地址
     *   4. 必须与网卡同网段 —— 网关是链路层邻居，跨网段的地址内核会直接
     *      返回 "Network is unreachable"，加了路由也是黑的。
     */
    fun validateManualGateway(context: Context, ip: String): GatewayCheck {
        if (!Ipv4.isValid(ip)) return GatewayCheck(false, "网关地址格式不合法")
        if (ip == "0.0.0.0" || ip == "255.255.255.255") {
            return GatewayCheck(false, "网关地址不能是 $ip")
        }

        val iface = resolveInterface(context)
            ?: return GatewayCheck(false, "未检测到可用的 IPv4 网卡")
        if (iface.ipv4.isEmpty()) {
            return GatewayCheck(false, "${iface.name} 当前只有 IPv6，无法配置 IPv4 网关", iface.name)
        }

        if (ip == iface.ipv4) {
            return GatewayCheck(false, "网关不能与 ${iface.name} 自身地址相同", iface.name)
        }
        if (!Ipv4.inSameSubnet(ip, iface.ipv4, iface.prefixLen)) {
            return GatewayCheck(
                false,
                "$ip 不在 ${iface.name} 的网段 ${iface.ipv4}/${iface.prefixLen} 内",
                iface.name
            )
        }
        return GatewayCheck(true, "", iface.name)
    }

    /**
     * 应用手动网关并锁定：校验通过 → 锁定该值 → 按多网卡度量重排默认路由。
     * 重排失败会回滚锁定，避免留下一个必然失败的配置。
     */
    fun applyManualGateway(context: Context, ip: String): GatewayCheck {
        val check = validateManualGateway(context, ip)
        if (!check.ok) {
            LogCollector.log("⚠ 手动网关 $ip 校验未通过: ${check.reason}")
            return check
        }

        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit {
            putString(PREF_MANUAL_GATEWAY, ip)
            putBoolean(PREF_MANUAL_LOCKED, true)
        }

        val res = reconfigure(context, force = true)
        if (!res.successV4) {
            releaseManualGateway(context)
            LogCollector.log("⚠ 手动网关 $ip 应用失败: ${res.detail}")
            return GatewayCheck(false, res.detail, check.interfaceName)
        }

        LogCollector.log("默认网关已锁定为 $ip（dev ${check.interfaceName}），刷新前自动逻辑不再覆盖")
        return check
    }

    // ────────────────────────────────────────────────────────────────────
    // 自动配置总开关
    // ────────────────────────────────────────────────────────────────────

    /**
     * 自动配置默认路由的总开关（默认开启）。
     *
     * 关闭后：开机自启、WiFi 连接/断开广播都不再改路由表；
     * 设置页里手动"应用 / 获取网关 / 切换网卡"仍可操作（用户显式动作）。
     */
    fun isAutoEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getBoolean(PREF_AUTO_ENABLED, true)

    fun setAutoEnabled(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .edit { putBoolean(PREF_AUTO_ENABLED, enabled) }
    }

    /** 自动路径是否应该动路由表：总开关开启，或用户手动锁定了网关（锁定值需要跟随网卡下发）。 */
    fun shouldAutoConfigure(context: Context): Boolean =
        isAutoEnabled(context) || lockedGateway(context) != null

    // ────────────────────────────────────────────────────────────────────
    // 网卡识别 / 用户选择
    // ────────────────────────────────────────────────────────────────────

    /** 用户手动指定的网卡名；空字符串表示"自动按优先级"。 */
    fun selectedInterfaceName(context: Context): String =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getString(PREF_INTERFACE, "").orEmpty().trim()

    /** 保存网卡选择；传空字符串表示恢复"自动"。 */
    fun selectInterface(context: Context, name: String) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .edit { putString(PREF_INTERFACE, name.trim()) }
    }

    /**
     * 所有可用的 IPv4 上网网卡，已过滤 lo / tun / tailscale 等虚拟网卡，
     * 并按 [INTERFACE_PRIORITY] 排序（有线 > WiFi > 蓝牙共享 > 蜂窝）。
     */
    fun allInterfaces(): List<InterfaceInfo> {
        val v4 = RootShell.exec("ip -o -f inet addr show").output.lineSequence()
            .mapNotNull { parseAddrLine(it) }
            .filter { validInterfaceName(it.name) }
            .distinctBy { it.name }
            .toList()
        // 只有 IPv6 的网卡（无 DHCPv4 / 无 CLAT）也必须进规划，否则 main 表不会有 v6 默认路由，
        // tailscaled 优先走 v6 时就连不上控制面。这类网卡 ipv4 记为空串。
        val v6Only = RootShell.exec("ip -o -f inet6 addr show").output.lineSequence()
            .mapNotNull { parseAddr6Interface(it) }
            .filter { validInterfaceName(it) && v4.none { info -> info.name == it } }
            .distinct()
            .map { InterfaceInfo(it, "", 0) }
            .toList()

        val parsed = (v4 + v6Only)
            .sortedWith(compareBy({ priority(it.name) }, { it.name }))
        if (parsed.isNotEmpty()) return parsed

        // 兜底：ip -o 解析不出时，至少把默认路由指向的网卡报出来
        val routeDev = defaultRouteDev() ?: return emptyList()
        return describeInterface(routeDev)?.let { listOf(it) }.orEmpty()
    }

    private fun validInterfaceName(name: String): Boolean =
        name != "lo" && SKIP_PREFIXES.none { name.startsWith(it) }

    /** 实际生效的优先网卡：用户指定 > 系统活跃网络对应的网卡 > 静态优先级第一块。 */
    fun resolveInterface(context: Context): InterfaceInfo? =
        preferredFrom(context, allInterfaces())

    /** 优先网卡当前的 IPv4 网关（多网卡时 main 表有多条默认路由，设置页只回显这一条） */
    fun preferredGateway(context: Context): String {
        val iface = resolveInterface(context) ?: return ""
        if (iface.ipv4.isEmpty()) return ""
        return gatewayOf(defaultRoutes(v6 = false), iface.name, v6 = false)
    }

    private fun preferredFrom(context: Context, list: List<InterfaceInfo>): InterfaceInfo? {
        if (list.isEmpty()) return null
        val selected = selectedInterfaceName(context)
        if (selected.isNotEmpty()) {
            list.firstOrNull { it.name == selected }?.let { return it }
        }
        val active = systemActiveInterface(context, list)
        if (active.isNotEmpty()) return list.first { it.name == active }
        return list.first()
    }

    /**
     * 系统当前活跃网络（netd 选定的默认网络）对应的网卡名。
     *
     * 实测（Android 5.1.1）：系统会在 WiFi 与蓝牙共享之间按 score 选默认网络，
     * 可能与我们的静态优先级相反（本次 BT PAN score 29 > WiFi 20）。
     * tailscaled 的出网应跟随系统选择，否则 WiFi 无外网时会出现“App 正常、tailscale 掉线”。
     * 取不到时返回空字符串，由静态优先级兜底。
     */
    @Suppress("DEPRECATION")
    private fun systemActiveInterface(context: Context, candidates: List<InterfaceInfo>): String {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val active = cm.activeNetworkInfo ?: return ""
        if (!active.isConnected) return ""
        val prefixes = when (active.type) {
            ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_WIMAX -> listOf("wlan")
            ConnectivityManager.TYPE_ETHERNET -> listOf("eth", "rndis", "usb")
            ConnectivityManager.TYPE_BLUETOOTH -> listOf("bt-pan")
            ConnectivityManager.TYPE_MOBILE,
            ConnectivityManager.TYPE_MOBILE_DUN,
            ConnectivityManager.TYPE_MOBILE_HIPRI -> listOf("rmnet")
            else -> emptyList()
        }
        if (prefixes.isEmpty()) return ""
        return candidates.firstOrNull { c -> prefixes.any { c.name.startsWith(it) } }?.name.orEmpty()
    }

    private fun defaultRouteDev(): String? =
        RootShell.exec("ip route show default").output.lineSequence()
            .mapNotNull { devOf(it) }
            .firstOrNull { it != "lo" }

    private fun describeInterface(name: String): InterfaceInfo? =
        RootShell.exec("ip -o -f inet addr show dev $name").output.lineSequence()
            .mapNotNull { parseAddrLine(it) }
            .firstOrNull { it.name == name }

    /** 解析 `ip -o -f inet addr show` 的一行：`2: wlan0    inet 192.168.1.5/24 brd ... scope global` */
    internal fun parseAddrLine(line: String): InterfaceInfo? {
        if (!line.contains("scope global")) return null
        val m = Regex("^\\d+:\\s+([^\\s:@]+)(?:@\\S+)?\\s+inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/(\\d+)")
            .find(line) ?: return null
        val prefix = m.groupValues[3].toIntOrNull() ?: return null
        return InterfaceInfo(m.groupValues[1], m.groupValues[2], prefix)
    }

    /** 解析 `ip -o -f inet6 addr show`：返回拥有全球（非 fe80）IPv6 地址的网卡名 */
    internal fun parseAddr6Interface(line: String): String? {
        if (!line.contains("scope global")) return null
        val m = Regex("^\\d+:\\s+([^\\s:@]+)(?:@\\S+)?\\s+inet6\\s+([0-9a-fA-F:]+)/")
            .find(line) ?: return null
        if (m.groupValues[2].startsWith("fe80")) return null
        return m.groupValues[1]
    }

    private fun devOf(routeLine: String): String? =
        Regex("\\bdev\\s+(\\S+)").find(routeLine)?.groupValues?.get(1)

    internal fun priority(name: String): Int =
        INTERFACE_PRIORITY.indexOf(name).let { if (it >= 0) it else INTERFACE_PRIORITY.size }

    // ────────────────────────────────────────────────────────────────────
    // 自动配置（WiFi 重连 / 开机自启）
    // ────────────────────────────────────────────────────────────────────

    /**
     * 按多网卡环境重排 main 表的默认路由（IPv4 + IPv6）。
     *
     * 实测依据（vivo Y51t L / Android 5.1.1）：netd 把每块网卡的默认路由放在独立的
     * per-netId 表里（如 table 1029，重启前后表名还会在 `bt-pan` 与 `1029` 之间变化），
     * main 表只有链路路由、没有 default；而 root（rule `uidrange 0-0 → main`）和
     * tailscaled（`fwmark 0x80000/0xff0000 → main`）都落在 main 表。所以：
     *
     * 1. 网关必须从 `ip route show table all` 里按 `dev` 解析（优先非 main 表）；
     * 2. 每块网卡在 main 里各写一条 default，优先网卡 metric 最小；
     * 3. 只写 main，不动 netd 的 per-net 表与 ip rule，也不碰 tailscale 的 table 52。
     *
     * @param force true 时即使当前条目已符合期望也重写一遍（开机/手动刷新）
     */
    fun reconfigure(context: Context, force: Boolean = false): ReconfigureResult {
        val ifaces = allInterfaces()
        val preferred = preferredFrom(context, ifaces)
        val selected = selectedInterfaceName(context)
        val manual = lockedGateway(context)

        if (ifaces.isEmpty()) {
            LogCollector.log("⚠ 未识别到可用的 IPv4 网卡，跳过默认路由配置")
        } else if (selected.isNotEmpty() && ifaces.none { it.name == selected }) {
            LogCollector.log("⚠ 指定网卡 $selected 当前不可用，回退到 ${preferred?.name ?: "无"}")
        }
        if (manual != null && preferred != null && preferred.ipv4.isNotEmpty() &&
            !Ipv4.inSameSubnet(manual, preferred.ipv4, preferred.prefixLen)
        ) {
            LogCollector.log(
                "⚠ 锁定网关 $manual 不在 ${preferred.name} 的网段 " +
                    "${preferred.ipv4}/${preferred.prefixLen} 内，仍按锁定值配置（需要时请手动刷新）"
            )
        }

        var v4Routes = defaultRoutes(v6 = false)
        // netd 建表/写默认路由是异步的：刚连上时 per-net 表里可能还没有 default，短轮询等一下
        if (preferred != null && preferred.ipv4.isNotEmpty() && manual == null &&
            gatewayOf(v4Routes, preferred.name, v6 = false).isEmpty()
        ) {
            v4Routes = awaitRoutes(preferred.name, v6 = false)
        }
        val v6Routes = defaultRoutes(v6 = true)

        val plannedV4 = planDefaults(context, ifaces, preferred, manual, v4Routes, v6 = false)
        val plannedV6 = planDefaults(context, ifaces, preferred, null, v6Routes, v6 = true)

        LogCollector.log(
            "优先网卡: ${preferred?.name ?: "无"}（" + when {
                preferred == null -> "无可用网卡"
                selected.isNotEmpty() && preferred.name == selected -> "用户指定"
                preferred.name == systemActiveInterface(context, ifaces) -> "系统活跃网络"
                else -> "优先级兜底"
            } + "）"
        )
        LogCollector.log(
            "网关发现(${ifaces.size} 网卡): " + ifaces.joinToString(", ") {
                "${it.name} v4=${gatewayOf(v4Routes, it.name, false).ifEmpty { "-" }}" +
                    "/v6=${gatewayOf(v6Routes, it.name, true).ifEmpty { "-" }}"
            }
        )
        LogCollector.log(
            "默认路由规划 v4=[" + plannedV4.joinToString(", ") { "${it.iface.name} via ${it.gateway} m${it.metric}" }
                .ifEmpty { "无" } + "] v6=[" +
                plannedV6.joinToString(", ") { "${it.iface.name} via ${it.gateway} m${it.metric}" }
                .ifEmpty { "无" } + "]，force=$force"
        )

        val (changedV4, failedV4) = reconcile(false, plannedV4, force)
        val (changedV6, failedV6) = reconcile(true, plannedV6, force)

        val v6: Boolean? = when {
            plannedV6.isEmpty() -> null
            else -> failedV6 == 0
        }
        return ReconfigureResult(
            gatewayIpv4 = plannedV4.firstOrNull { it.iface.name == preferred?.name }?.gateway.orEmpty(),
            successV4 = plannedV4.isNotEmpty() && failedV4 == 0,
            successV6 = v6,
            detail = buildDetail(plannedV4.size, failedV4, changedV4, plannedV6.size, failedV6),
            interfaceName = preferred?.name.orEmpty(),
            manual = manual != null
        )
    }

    /** 一条待写入的默认路由 */
    private data class PlannedDefault(val iface: InterfaceInfo, val gateway: String, val metric: Int)

    /** main 表里现有的默认路由 */
    internal data class ExistingDefault(val dev: String, val gateway: String, val metric: Int)

    /** `ip route show table all` 里的一行路由（含所在表） */
    internal data class TableRoute(
        val table: String,
        val dev: String,
        val gateway: String,
        val metric: Int,
        val isDefault: Boolean
    )

    /**
     * 解析 `ip route show table all` 的一行。注意：
     * - main 表的行**没有** `table` 字段，其它表才有（值可能是网卡名也可能是数字，如 1029）；
     * - `unreachable / blackhole / prohibit / throw` 不是真实路由，直接忽略。
     */
    internal fun parseTableRoute(line: String): TableRoute? {
        val l = line.trim()
        if (l.isEmpty()) return null
        if (l.startsWith("unreachable") || l.startsWith("blackhole") ||
            l.startsWith("prohibit") || l.startsWith("throw")
        ) return null
        val dev = devOf(l) ?: return null
        val table = Regex("\\btable\\s+(\\S+)").find(l)?.groupValues?.get(1) ?: "main"
        val gateway = Regex("\\bvia\\s+(\\S+)").find(l)?.groupValues?.get(1).orEmpty()
        val metric = Regex("\\bmetric\\s+(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return TableRoute(table, dev, gateway, metric, l.startsWith("default"))
    }

    /** 所有表里的默认路由（IPv4 或 IPv6），用于发现每块网卡的网关 */
    private fun defaultRoutes(v6: Boolean): List<TableRoute> =
        RootShell.exec(if (v6) "ip -6 route show table all" else "ip route show table all")
            .output.lineSequence()
            .mapNotNull { parseTableRoute(it) }
            .filter { it.isDefault }
            .toList()

    /** 按 dev 从默认路由里取网关：优先 netd 的 per-net 表，其次 main */
    internal fun gatewayOf(routes: List<TableRoute>, dev: String, v6: Boolean): String {
        val candidates = routes.filter { it.dev == dev && it.gateway.isNotEmpty() }
        val valid = if (v6) candidates.filter { it.gateway.contains(':') }
        else candidates.filter { Ipv4.isValid(it.gateway) }
        return (valid.firstOrNull { it.table != "main" } ?: valid.firstOrNull())?.gateway.orEmpty()
    }

    /** per-net 默认路由出现前的短轮询（iOS 换网瞬间 netd 还没建好表） */
    private fun awaitRoutes(dev: String, v6: Boolean, timeoutMs: Long = 5_000): List<TableRoute> {
        var routes = defaultRoutes(v6)
        var waited = 0L
        while (gatewayOf(routes, dev, v6).isEmpty() && waited < timeoutMs) {
            Thread.sleep(500)
            waited += 500
            routes = defaultRoutes(v6)
        }
        if (waited > 0) {
            LogCollector.log(
                "等待 $dev 的默认路由 ${waited}ms" +
                    if (gatewayOf(routes, dev, v6).isNotEmpty()) "（已就绪）" else "（仍无）"
            )
        }
        return routes
    }

    /**
     * 为每块网卡推断网关并分配 metric：优先网卡（含手动锁定值）→ 100，其余按优先级 101、102…
     * 网关来源：手动锁定（仅 v4、仅优先网卡）> WiFi DHCP（仅 v4）> 各表默认路由 > 上次成功使用的网关。
     */
    private fun planDefaults(
        context: Context,
        ifaces: List<InterfaceInfo>,
        preferred: InterfaceInfo?,
        manual: String?,
        routes: List<TableRoute>,
        v6: Boolean
    ): List<PlannedDefault> {
        val ordered = ifaces.sortedWith(
            compareBy({ if (it.name == preferred?.name) 0 else 1 }, { priority(it.name) }, { it.name })
        )
        val planned = mutableListOf<PlannedDefault>()
        var metric = METRIC_BASE
        for (iface in ordered) {
            if (metric >= METRIC_BASE + METRIC_RANGE) break
            // 只有 IPv6 的网卡不参与 IPv4 规划
            if (!v6 && iface.ipv4.isEmpty()) continue
            val gateway = gatewayFor(context, iface, preferred, manual, routes, v6)
            when {
                gateway.isEmpty() -> {
                    LogCollector.log("⚠ ${iface.name} 拿不到${if (v6) " IPv6" else ""}网关，跳过该网卡的默认路由")
                    continue
                }
                // IPv6 网关通常是链路本地地址，不做同网段校验
                !v6 && !Ipv4.inSameSubnet(gateway, iface.ipv4, iface.prefixLen) -> {
                    LogCollector.log(
                        "⚠ ${iface.name} 的网关 $gateway 不在网段 " +
                            "${iface.ipv4}/${iface.prefixLen} 内，跳过该网卡的默认路由"
                    )
                    continue
                }
            }
            planned += PlannedDefault(iface, gateway, metric)
            rememberGateway(context, iface.name, gateway, v6)
            metric++
        }
        return planned
    }

    private fun gatewayFor(
        context: Context,
        iface: InterfaceInfo,
        preferred: InterfaceInfo?,
        manual: String?,
        routes: List<TableRoute>,
        v6: Boolean
    ): String {
        if (!v6 && iface.name == preferred?.name && manual != null) return manual
        if (!v6 && iface.name.startsWith("wlan")) {
            wifiDhcpGateway(context).takeIf { it.isNotEmpty() }?.let { return it }
        }
        gatewayOf(routes, iface.name, v6).takeIf { it.isNotEmpty() }?.let { return it }
        // IPv6 网关不做缓存兜底：RA 过期后缓存值会让 main 里留下指向失效网关的永恒条目，
        // 宁可让本轮不写（reconcile 会把旧条目清掉），等下一次通告再补。
        if (v6) return ""
        return lastGateway(context, iface.name, v6)
    }

    /**
     * 收敛 main 表的默认路由：先补齐缺的条目，再删除多余的（本应用 metric 区间内、
     * 网卡已消失或参数变化的），顺序保证切换过程中始终有一条可用默认路由。
     *
     * 注意“我们的条目”只按 metric 区间判定，不按网卡集合判定 —— 否则所有网卡都断开时
     * （集合为空）就永远清理不掉残留条目。
     *
     * @return Pair(实际改动条目数, 失败条目数)
     */
    private fun reconcile(v6: Boolean, planned: List<PlannedDefault>, force: Boolean): Pair<Int, Int> {
        val existing = currentDefaults(v6)
        // 已有比我们 metric 更小的默认路由时，kernel 会优先用它的，提示一下避免误判为没生效
        existing.firstOrNull { it.metric < METRIC_BASE }?.let {
            LogCollector.log(
                "⚠ main 表存在非本应用的${if (v6) " IPv6" else ""}默认路由 dev=${it.dev} metric=${it.metric}，" +
                    "本应用写入的 metric≥$METRIC_BASE 条目可能不生效"
            )
        }
        val ours = existing.filter { it.metric in METRIC_BASE until METRIC_BASE + METRIC_RANGE }
        val oursKeys = ours.map { Triple(it.dev, it.gateway, it.metric) }.toSet()

        var changed = 0
        var failed = 0

        for (p in planned) {
            val key = Triple(p.iface.name, p.gateway, p.metric)
            if (!force && key in oursKeys) continue
            val res = if (force) {
                // force：先尝试 change（同 dev+gw 只改 metric，不断流），失败再 add
                val changeRes = applyRoute(v6, "change", p.gateway, p.iface.name, p.metric)
                if (changeRes.success) changeRes
                else applyRoute(v6, "add", p.gateway, p.iface.name, p.metric)
            } else {
                applyRoute(v6, "add", p.gateway, p.iface.name, p.metric)
            }
            if (res.success) changed++
            else {
                failed++
                LogCollector.log(
                    "⚠ ${if (v6) "IPv6 " else "IPv4 "}默认路由写入失败 ${p.iface.name} via ${p.gateway}: " +
                        res.output.ifBlank { res.error }
                )
            }
        }

        val plannedKeys = planned.map { Triple(it.iface.name, it.gateway, it.metric) }.toSet()
        // 重新读一次：force 模式下 change 可能已经把旧条目原地替换掉了，避免删不存在的路由
        val now = currentDefaults(v6)
        for (stale in ours) {
            val key = Triple(stale.dev, stale.gateway, stale.metric)
            if (key in plannedKeys) continue
            if (now.none { Triple(it.dev, it.gateway, it.metric) == key }) continue
            val via = if (stale.gateway.isEmpty()) "" else "via ${stale.gateway} "
            val res = RootShell.exec(
                "${if (v6) "ip -6 route" else "ip route"} del default ${via}dev ${stale.dev} metric ${stale.metric}"
            )
            if (res.success) changed++ else LogCollector.log("⚠ 旧默认路由清理失败 dev=${stale.dev}")
        }

        if (changed > 0) {
            LogCollector.log(
                "main 表${if (v6) " IPv6" else " IPv4"}默认路由已更新：" +
                    planned.joinToString(", ") { "${it.iface.name}(metric ${it.metric})" }.ifEmpty { "已清空" }
            )
        } else if (failed == 0 && planned.isNotEmpty()) {
            LogCollector.log("main 表${if (v6) " IPv6" else " IPv4"}默认路由已符合期望，无需改动")
        }
        return changed to failed
    }

    /**
     * 写一条 main 表默认路由。网关不在 main 的同网段路由里时，内核会报 unreachable，
     * 这时用 `onlink` 重试一次（多网卡场景下 inet 的链路路由可能只存在于 per-net 表）。
     */
    private fun applyRoute(
        v6: Boolean,
        action: String,
        gateway: String,
        dev: String,
        metric: Int
    ): RootShell.CommandResult {
        val ip = if (v6) "ip -6 route" else "ip route"
        val via = if (gateway.isEmpty()) "" else "via $gateway "
        val res = RootShell.exec("$ip $action default ${via}dev $dev metric $metric")
        if (res.success) return res
        return RootShell.exec("$ip $action default ${via}dev $dev onlink metric $metric")
    }

    private fun currentDefaults(v6: Boolean): List<ExistingDefault> =
        RootShell.exec(if (v6) "ip -6 route show default" else "ip route show default")
            .output.lineSequence()
            .mapNotNull { parseDefaultLine(it) }
            .toList()

    /** 解析 `ip route show default` 的一行，如 `default via 192.168.1.1 dev wlan0 metric 100`。 */
    internal fun parseDefaultLine(line: String): ExistingDefault? {
        if (!line.startsWith("default")) return null
        val dev = devOf(line) ?: return null
        val gateway = Regex("\\bvia\\s+(\\S+)").find(line)?.groupValues?.get(1).orEmpty()
        val metric = Regex("\\bmetric\\s+(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return ExistingDefault(dev, gateway, metric)
    }

    private fun rememberGateway(context: Context, iface: String, gateway: String, v6: Boolean) {
        val key = PREF_LAST_GATEWAY_PREFIX + iface + if (v6) "_v6" else ""
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .edit { putString(key, gateway) }
    }

    private fun lastGateway(context: Context, iface: String, v6: Boolean): String {
        val key = PREF_LAST_GATEWAY_PREFIX + iface + if (v6) "_v6" else ""
        return PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getString(key, "").orEmpty().trim()
    }

    private fun wifiDhcpGateway(context: Context): String {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return ""
        val gateway = formatIp(wm.dhcpInfo.gateway)
        return if (gateway == "0.0.0.0") "" else gateway
    }

    private fun buildDetail(
        plannedV4: Int,
        failedV4: Int,
        changedV4: Int,
        plannedV6: Int,
        failedV6: Int
    ): String {
        val v4 = when {
            plannedV4 == 0 -> "IPv4 默认路由未配置"
            failedV4 > 0 -> "IPv4 默认路由 $plannedV4 条，失败 $failedV4 条"
            changedV4 > 0 -> "IPv4 默认路由 $plannedV4 条已更新"
            else -> "IPv4 默认路由 $plannedV4 条无变化"
        }
        val v6 = when {
            plannedV6 == 0 -> "IPv6 跳过"
            failedV6 > 0 -> "IPv6 默认路由 $plannedV6 条，失败 $failedV6 条"
            else -> "IPv6 默认路由 $plannedV6 条 OK"
        }
        return "$v4；$v6"
    }

    private fun formatIp(ip: Int): String =
        "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
}
