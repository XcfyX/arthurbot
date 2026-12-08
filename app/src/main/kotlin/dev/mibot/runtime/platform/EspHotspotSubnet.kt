package dev.mibot.runtime.platform

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Local AP has no Android ConnectivityManager Wi-Fi Network; its Linux interface still owns an IP. */
data class EspHotspotSubnet(val gateway: String, val prefixLength: Int) {
    fun contains(ip: String): Boolean {
        val bytes = runCatching { InetAddress.getByName(ip) as? Inet4Address }.getOrNull()?.address ?: return false
        val local = runCatching { InetAddress.getByName(gateway) as? Inet4Address }.getOrNull()?.address ?: return false
        val bits = prefixLength.coerceIn(0, 32)
        return (0 until 4).all { i ->
            val mask = when { bits >= (i + 1) * 8 -> 255; bits <= i * 8 -> 0
                else -> 255 shl (8 - (bits - i * 8)) and 255 }
            (bytes[i].toInt() and mask) == (local[i].toInt() and mask)
        }
    }

    /** Scan at most a /24 subnet. Only read-only /api/status probes may be sent. */
    fun candidateAddresses(): List<String> {
        if (prefixLength !in 24..30) return emptyList()
        val local = (InetAddress.getByName(gateway) as Inet4Address).address
        val start = local[3].toInt() and 255
        val hostBits = 32 - prefixLength
        val blockSize = 1 shl hostBits
        val base = (start / blockSize) * blockSize
        val prefix = local.take(3).joinToString(".") { (it.toInt() and 255).toString() }
        return (base + 1 until base + blockSize - 1)
            .filter { it != start }.map { "$prefix.$it" }
    }
}

/** One IPv4 address entry of a Linux interface, reduced to what the AP classification needs. */
internal data class HotspotInterfaceAddress(
    val interfaceName: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    /** IPv4 site-local address; the caller drops anything else before it reaches here. */
    val address: String,
    val prefixLength: Int,
)

/**
 * Which `wlan*` interface is the phone's own hotspot.
 *
 * The caller supplies the interfaces that Android's ConnectivityManager says carry a STA Wi-Fi
 * Network, so the decision never depends on whether that network happens to have internet. A local
 * SoftAP has no ConnectivityManager Network at all: it is identified purely by the interface that is
 * *not* the STA one (`wlan1`/`wlan2`/`ap0` beside `wlan0`), or by an already-AP-named interface.
 */
internal object EspHotspotInterfacePolicy {
    fun isHotspotCandidate(interfaceName: String, staInterfaceNames: Set<String>): Boolean {
        val name = interfaceName.lowercase()
        if (staInterfaceNames.any { it.lowercase() == name }) return false
        return name.startsWith("ap") || name.startsWith("softap") || name.startsWith("swlan") ||
            name.startsWith("wlan")
    }

    fun select(addresses: List<HotspotInterfaceAddress>, staInterfaceNames: Set<String>): EspHotspotSubnet? =
        addresses.asSequence()
            .filter { it.isUp && !it.isLoopback }
            .filter { isHotspotCandidate(it.interfaceName, staInterfaceNames) }
            .map { EspHotspotSubnet(it.address, it.prefixLength) }
            .firstOrNull()
}

internal object EspHotspotSubnetProbe {
    /** Last logged detection, so a 10 Hz callback storm does not rotate the device log by itself. */
    @Volatile private var lastLogged: String? = null

    /**
     * Do not mistake a cellular/VPN interface for the ESP's local hotspot, and do not mistake the
     * STA `wlan0` for it either. [staInterfaceNames] comes from the actual Wi-Fi Networks Android
     * reports, not from their validation state.
     */
    fun detect(staInterfaceNames: Set<String>): EspHotspotSubnet? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val addresses = interfaces.flatMap { iface ->
            iface.interfaceAddresses.mapNotNull { item ->
                val address = item.address as? Inet4Address ?: return@mapNotNull null
                val prefixLength = item.networkPrefixLength.toInt()
                if (!address.isSiteLocalAddress || prefixLength !in 24..30) return@mapNotNull null
                HotspotInterfaceAddress(iface.name, iface.isUp, iface.isLoopback,
                    address.hostAddress ?: return@mapNotNull null, prefixLength)
            }
        }
        EspHotspotInterfacePolicy.select(addresses, staInterfaceNames).also {
            // Network callbacks fire many times per second around hotspot/VPN changes; the interface
            // list is diagnostic, so log it only when the answer actually changes.
            val sta = staInterfaceNames.sorted().joinToString(",").ifEmpty { "none" }
            val line = "AP_PROBE staIfaces=$sta result=${it?.gateway ?: "none"}"
            if (line != lastLogged) {
                lastLogged = line
                android.util.Log.i("MiBotEspCommand", "$line ifaces=${interfaces.joinToString { i -> i.name }}")
            }
        }
    }.getOrNull()
}
