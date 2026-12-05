package app.roomeq.android.engine.serve

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress

class PrivateNetTest {
    private fun ip(s: String) = InetAddress.getByName(s)
    private fun la(s: String, link: PrivateNet.Link = PrivateNet.Link.WIFI, active: Boolean = true) = PrivateNet.LocalAddress(ip(s), link, active)

    @Test
    fun `only the three private ranges count`() {
        for (s in listOf("10.0.0.0", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.0.1", "192.168.255.254")) assertTrue(PrivateNet.isRfc1918(ip(s)), s)
        for (s in listOf("9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0", "192.167.1.1", "192.169.0.1", "100.64.0.1", "169.254.1.1", "127.0.0.1", "8.8.8.8", "0.0.0.0",
            "::1", "fd00::1", "fe80::1", "::ffff:8.8.8.8")) assertFalse(PrivateNet.isRfc1918(ip(s)), s)
        assertTrue(PrivateNet.isRfc1918(ip("::ffff:10.1.2.3")))   // an IPv4-mapped peer is its IPv4 address
    }

    @Test
    fun `picks the private address on the active wifi or wired network`() {
        val p = PrivateNet.pick(listOf(la("100.70.0.5", PrivateNet.Link.OTHER), la("192.168.1.20", active = true), la("10.0.0.7", PrivateNet.Link.ETHERNET, active = false)))
        assertEquals("192.168.1.20", (p as PrivateNet.Pick.Use).address.address.hostAddress)
        val active = PrivateNet.pick(listOf(la("192.168.1.20", active = false), la("10.0.0.7", PrivateNet.Link.ETHERNET, active = true)))
        assertEquals("10.0.0.7", (active as PrivateNet.Pick.Use).address.address.hostAddress)
    }

    @Test
    fun `no private address gives a plain message`() {
        val none = PrivateNet.pick(emptyList()) as PrivateNet.Pick.None
        assertTrue(none.message.contains("no network address"))
        val vpnOnly = PrivateNet.pick(listOf(la("10.8.0.2", PrivateNet.Link.OTHER), la("100.64.0.3", PrivateNet.Link.OTHER))) as PrivateNet.Pick.None
        assertTrue(vpnOnly.message.contains("mobile data or a VPN"), vpnOnly.message)
        val pub = PrivateNet.pick(listOf(la("203.0.113.9"))) as PrivateNet.Pick.None
        assertTrue(pub.message.contains("no private address"), pub.message)
        // a private address that sits on mobile data or a VPN is not used
        assertTrue(PrivateNet.pick(listOf(la("10.8.0.2", PrivateNet.Link.OTHER))) is PrivateNet.Pick.None)
    }
}
