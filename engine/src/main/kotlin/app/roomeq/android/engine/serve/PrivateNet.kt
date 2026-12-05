package app.roomeq.android.engine.serve

import java.net.Inet4Address
import java.net.InetAddress

/**
 * The only addresses the test-sound server listens on and the only ones it answers: private IPv4 (RFC 1918: 10.0.0.0/8,
 * 172.16.0.0/12, 192.168.0.0/16). Nothing here knows any particular network, server or IP.
 */
object PrivateNet {
    fun isRfc1918(a: InetAddress): Boolean {
        if (a !is Inet4Address) return false   // an IPv4-mapped IPv6 peer is already an Inet4Address in Java
        val b = a.address
        val o0 = b[0].toInt() and 0xff
        val o1 = b[1].toInt() and 0xff
        return o0 == 10 || (o0 == 172 && o1 in 16..31) || (o0 == 192 && o1 == 168)
    }

    enum class Link { WIFI, ETHERNET, OTHER }

    /** One address of the phone: [link] is the kind of network it sits on, [active] is true on the network the phone uses by default. */
    class LocalAddress(val address: InetAddress, val link: Link, val active: Boolean, val name: String = "")

    sealed class Pick {
        class Use(val address: LocalAddress) : Pick()
        /** [message] is for the user, in plain words. */
        class None(val message: String) : Pick()
    }

    /**
     * The address Music Assistant can reach: a private address on the active Wi-Fi or wired network; else one on any Wi-Fi or wired network.
     * Addresses on mobile data or a VPN are never used (Music Assistant is not on them).
     */
    fun pick(all: List<LocalAddress>): Pick {
        val usable = all.filter { it.link != Link.OTHER }
        val priv = usable.filter { isRfc1918(it.address) }
        priv.firstOrNull { it.active }?.let { return Pick.Use(it) }
        priv.firstOrNull()?.let { return Pick.Use(it) }
        return Pick.None(
            when {
                all.isEmpty() -> "The phone has no network address, so it cannot serve the test sounds to Music Assistant. Connect it to the same Wi-Fi or wired network as Music Assistant and try again."
                usable.isEmpty() -> "The phone is not on a Wi-Fi or wired network (only mobile data or a VPN), so Music Assistant could not reach it. Connect the phone to the same Wi-Fi as Music Assistant and try again."
                else -> "The phone's Wi-Fi or wired network has no private address (10.x.x.x, 172.16-31.x.x or 192.168.x.x), and the app serves the test sounds only on a private network. Connect to your home network and try again."
            },
        )
    }
}
