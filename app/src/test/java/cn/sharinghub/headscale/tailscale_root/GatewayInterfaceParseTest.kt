package cn.sharinghub.headscale.tailscale_root

import cn.sharinghub.headscale.tailscale_root.core.GatewayManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网卡识别相关的纯解析逻辑（数据取自 `ip -o -f inet addr show` 的真实输出格式）。
 */
class GatewayInterfaceParseTest {

    @Test
    fun parsesWifiInterface() {
        val line = "2: wlan0    inet 192.168.31.55/24 brd 192.168.31.255 scope global wlan0\\" +
            "       valid_lft forever preferred_lft forever"
        val info = GatewayManager.parseAddrLine(line)
        assertEquals("wlan0", info?.name)
        assertEquals("192.168.31.55", info?.ipv4)
        assertEquals(24, info?.prefixLen)
    }

    @Test
    fun parsesBluetoothAndEthernetAndCellular() {
        assertEquals(
            "bt-pan",
            GatewayManager.parseAddrLine("5: bt-pan    inet 192.168.44.129/24 brd 192.168.44.255 scope global bt-pan\\")?.name
        )
        assertEquals(
            "eth0",
            GatewayManager.parseAddrLine("6: eth0@if5    inet 10.0.0.5/16 brd 10.0.255.255 scope global eth0")?.name
        )
        val cellular = GatewayManager.parseAddrLine(
            "23: rmnet_data0    inet 10.120.5.6/30 brd 10.120.5.7 scope global rmnet_data0"
        )
        assertEquals("rmnet_data0", cellular?.name)
        assertEquals(30, cellular?.prefixLen)
    }

    @Test
    fun ignoresIpv6LoopbackAndLinkLocalLines() {
        assertNull(GatewayManager.parseAddrLine("7: wlan0    inet6 fe80::1234/64 scope link"))
        assertNull(GatewayManager.parseAddrLine("1: lo    inet 127.0.0.1/8 scope host lo"))
        assertNull(GatewayManager.parseAddrLine("8: bt-pan    inet 169.254.10.2/16 brd 169.254.255.255 scope link bt-pan"))
        assertNull(GatewayManager.parseAddrLine("garbage line"))
    }

    @Test
    fun parsesDefaultRouteLinesWithMetric() {
        val withMetric = GatewayManager.parseDefaultLine("default via 192.168.1.1 dev wlan0 metric 100")
        assertEquals("wlan0", withMetric?.dev)
        assertEquals("192.168.1.1", withMetric?.gateway)
        assertEquals(100, withMetric?.metric)

        // 没有 metric 时按 0 处理（系统/其它组件写的）
        val noMetric = GatewayManager.parseDefaultLine("default via 192.168.44.1 dev bt-pan")
        assertEquals(0, noMetric?.metric)

        // 无 via（点对点 / scope link）
        val noVia = GatewayManager.parseDefaultLine("default dev rmnet0 scope link")
        assertEquals("", noVia?.gateway)

        assertNull(GatewayManager.parseDefaultLine("192.168.44.0/24 dev bt-pan proto kernel scope link"))
    }

    @Test
    fun parsesTableAllLinesAndDetectsMainTable() {
        // main 表的行没有 table 字段
        val link = GatewayManager.parseTableRoute(
            "192.168.44.0/24 dev bt-pan  proto kernel  scope link  src 192.168.44.10  metric 229"
        )
        assertEquals("main", link?.table)
        assertEquals(false, link?.isDefault)

        // netd 的 per-net 表：表名可能是网卡名，也可能是数字（实测同一网络重启前后不同）
        val named = GatewayManager.parseTableRoute(
            "default via 192.168.44.1 dev bt-pan  table bt-pan  proto static"
        )
        assertEquals("bt-pan", named?.table)
        assertEquals(true, named?.isDefault)
        assertEquals("192.168.44.1", named?.gateway)

        val numeric = GatewayManager.parseTableRoute(
            "default via 192.168.44.1 dev bt-pan  table 1029  proto static"
        )
        assertEquals("1029", numeric?.table)

        val v6 = GatewayManager.parseTableRoute(
            "default via fe80::2abe:43ff:fedd:f6bf dev bt-pan  table 1029  proto ra  metric 1024  expires 7182sec"
        )
        assertEquals("fe80::2abe:43ff:fedd:f6bf", v6?.gateway)
        assertEquals(1024, v6?.metric)

        assertNull(
            GatewayManager.parseTableRoute(
                "unreachable default dev lo  table 0  proto kernel  metric 4294967295  error -101"
            )
        )
        assertNull(GatewayManager.parseTableRoute(""))
    }

    @Test
    fun prefersPerNetGatewayOverMain() {
        val routes = listOfNotNull(
            GatewayManager.parseTableRoute("default via 192.168.44.1 dev bt-pan  table 1029  proto static"),
            GatewayManager.parseTableRoute("default via 192.168.99.1 dev bt-pan"),
            GatewayManager.parseTableRoute("default via fe80::1 dev bt-pan  table 1029  proto ra  metric 1024")
        )
        assertEquals("192.168.44.1", GatewayManager.gatewayOf(routes, "bt-pan", v6 = false))
        assertEquals("fe80::1", GatewayManager.gatewayOf(routes, "bt-pan", v6 = true))
        // 没有默认路由的网卡不应拿到别人的网关
        assertEquals("", GatewayManager.gatewayOf(routes, "wlan0", v6 = false))
    }

    @Test
    fun detectsIpv6OnlyInterfaces() {
        assertEquals(
            "wlan0",
            GatewayManager.parseAddr6Interface(
                "39: wlan0    inet6 240a:4298:200:3886:72d9:23ff:fe86:db3d/64 scope global dynamic \\       valid_lft 2591995sec preferred_lft 604795sec"
            )
        )
        // 链路本地地址不算“可用 IPv6 网卡”
        assertNull(
            GatewayManager.parseAddr6Interface(
                "29: bt-pan    inet6 fe80::72d9:23ff:fe86:db3d/64 scope link \\       valid_lft forever preferred_lft forever"
            )
        )
        assertNull(
            GatewayManager.parseAddr6Interface(
                "1: lo    inet6 ::1/128 scope host \\       valid_lft forever preferred_lft forever"
            )
        )
        // v4 行（同样带 scope global）不能被误判成 v6
        assertNull(
            GatewayManager.parseAddr6Interface(
                "39: wlan0    inet 192.168.137.103/24 brd 192.168.137.255 scope global wlan0"
            )
        )
    }

    @Test
    fun defaultPriorityIsEthernetThenWifiThenBluetoothThenCellular() {
        val eth = GatewayManager.priority("eth0")
        val wlan = GatewayManager.priority("wlan0")
        val btPan = GatewayManager.priority("bt-pan")
        val rmnet = GatewayManager.priority("rmnet_data0")

        assertTrue(eth < wlan)
        assertTrue(wlan < btPan)
        assertTrue(btPan < rmnet)
        // USB/RNDIS 共享按有线处理
        assertTrue(GatewayManager.priority("rndis0") < wlan)
        assertTrue(GatewayManager.priority("usb0") < wlan)
    }
}
