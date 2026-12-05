package app.roomeq.android.serve

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.roomeq.android.engine.serve.AddressSource
import app.roomeq.android.engine.serve.PrivateNet
import java.net.Inet4Address

/** The phone's IPv4 addresses per network (Wi-Fi, wired, other), the active network flagged. The server code picks among them ([PrivateNet.pick]). */
class AndroidAddresses(private val ctx: Context) : AddressSource {
    @Suppress("DEPRECATION")
    override fun candidates(): List<PrivateNet.LocalAddress> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        val out = ArrayList<PrivateNet.LocalAddress>()
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            val lp = cm.getLinkProperties(n) ?: continue
            val link = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> PrivateNet.Link.OTHER
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PrivateNet.Link.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> PrivateNet.Link.ETHERNET
                else -> PrivateNet.Link.OTHER
            }
            for (la in lp.linkAddresses) {
                val a = la.address
                if (a is Inet4Address) out += PrivateNet.LocalAddress(a, link, n == active, lp.interfaceName ?: "")
            }
        }
        return out
    }
}
