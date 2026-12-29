package cokacremote.host

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

internal const val PORT = 7443

/** The network interface of Tailscale and this device's own addresses on it. */
internal data class Link(val name: String, val v4: InetAddress, val v6: InetAddress)

/** Whether Tailscale gives out this address: 100.64.0.0/10 or fd7a:115c:a1e0::/48. */
internal fun isTailscale(address: InetAddress): Boolean {
    val bytes = address.address
    return when (address) {
        is Inet4Address -> bytes[0] == 100.toByte() && bytes[1].toInt() and 0xC0 == 64
        is Inet6Address -> bytes.copyOf(6).contentEquals(byteArrayOf(0xfd.toByte(), 0x7a, 0x11, 0x5c, 0xa1.toByte(), 0xe0.toByte()))
        else -> false
    }
}

/**
 * The interface, if it is Tailscale's. Phone companies and other VPNs also use 100.64.0.0/10, so
 * that alone proves nothing. The IPv6 range is Tailscale's own.
 */
internal fun tailscaleLink(name: String?, addresses: List<InetAddress>): Link? {
    val own = addresses.filter(::isTailscale)
    return Link(name ?: return null, own.find { it is Inet4Address } ?: return null, own.find { it is Inet6Address } ?: return null)
}

/** Scheme, host and port that a browser sends for a typed address, or null if it is not one. */
internal fun webOrigin(typed: String): String? {
    val text = typed.trim()
    val uri = runCatching { URI(if ("://" in text) text else "https://$text") }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host == null || uri.userInfo != null) return null
    if (uri.host.startsWith("[")) return null // This host listens on its IPv4 address only.
    if (IPV4.matches(uri.host) && uri.host.split('.').any { it.length > 1 && it[0] == '0' }) return null // Another address in a browser.
    val port = when (uri.port) {
        -1 -> ":$PORT"
        443 -> ""
        else -> ":${uri.port}"
    }
    return "https://${uri.host.lowercase()}$port"
}

/** The host name or address in such an origin, as a certificate has it. */
internal fun hostOf(origin: String): String = origin.substringAfter("://").substringBefore(':').removeSuffix(".")
