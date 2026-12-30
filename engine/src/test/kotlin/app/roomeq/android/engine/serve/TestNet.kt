package app.roomeq.android.engine.serve

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Test helper: the address the real-socket tests listen on. */
object TestNet {
    /** An RFC 1918 IPv4 address of this machine, or null (then the real-socket tests are skipped, and say so). */
    fun privateAddress(): InetAddress? = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && PrivateNet.isRfc1918(it) }
}
