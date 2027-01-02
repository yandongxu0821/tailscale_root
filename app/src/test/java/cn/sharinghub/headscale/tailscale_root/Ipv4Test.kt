package cn.sharinghub.headscale.tailscale_root

import cn.sharinghub.headscale.tailscale_root.core.Ipv4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv4Test {

    @Test
    fun formatCheckRejectsOutOfRangeAndGarbage() {
        assertTrue(Ipv4.isValid("192.168.10.1"))
        assertTrue(Ipv4.isValid("0.0.0.0"))
        assertFalse(Ipv4.isValid("192.168.10.256"))
        assertFalse(Ipv4.isValid("192.168.10"))
        assertFalse(Ipv4.isValid("192.168.10.1.1"))
        assertFalse(Ipv4.isValid(""))
        assertFalse(Ipv4.isValid("bt-pan"))
    }

    @Test
    fun toLongMatchesDottedQuad() {
        assertEquals(0xC0A80A01L, Ipv4.toLong("192.168.10.1"))
        assertEquals(0L, Ipv4.toLong("0.0.0.0"))
        assertEquals(null, Ipv4.toLong("300.1.1.1"))
    }

    @Test
    fun sameSubnetUsesPrefixMask() {
        // /24：同网段
        assertTrue(Ipv4.inSameSubnet("192.168.10.1", "192.168.10.44", 24))
        // /24：跨网段
        assertFalse(Ipv4.inSameSubnet("192.168.11.1", "192.168.10.44", 24))
        // /25：前半段与后半段不同网段
        assertTrue(Ipv4.inSameSubnet("192.168.10.120", "192.168.10.100", 25))
        assertFalse(Ipv4.inSameSubnet("192.168.10.200", "192.168.10.100", 25))
        // /32：仅自身
        assertTrue(Ipv4.inSameSubnet("10.0.0.1", "10.0.0.1", 32))
        assertFalse(Ipv4.inSameSubnet("10.0.0.2", "10.0.0.1", 32))
        // 非法前缀
        assertFalse(Ipv4.inSameSubnet("10.0.0.1", "10.0.0.2", 0))
        assertFalse(Ipv4.inSameSubnet("10.0.0.1", "10.0.0.2", 33))
    }
}
