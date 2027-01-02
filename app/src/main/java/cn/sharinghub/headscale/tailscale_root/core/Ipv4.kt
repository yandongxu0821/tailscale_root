package cn.sharinghub.headscale.tailscale_root.core

/**
 * IPv4 地址/网段的纯函数工具（不依赖 Android，方便单测）。
 */
object Ipv4 {

    private val IPV4_REGEX =
        Regex("^((25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)$")

    /** 是否为合法的点分十进制 IPv4 字面量。 */
    fun isValid(ip: String): Boolean = IPV4_REGEX.matches(ip)

    /** 转 32 位无符号整数；非法时返回 null。 */
    fun toLong(ip: String): Long? {
        if (!isValid(ip)) return null
        var value = 0L
        for (part in ip.split('.')) {
            value = (value shl 8) or part.toLong()
        }
        return value
    }

    /** 两个地址是否落在同一网段（prefixLen 取 1..32）。 */
    fun inSameSubnet(a: String, b: String, prefixLen: Int): Boolean {
        if (prefixLen !in 1..32) return false
        val x = toLong(a) ?: return false
        val y = toLong(b) ?: return false
        val mask = ((1L shl prefixLen) - 1) shl (32 - prefixLen)
        return (x and mask) == (y and mask)
    }
}
