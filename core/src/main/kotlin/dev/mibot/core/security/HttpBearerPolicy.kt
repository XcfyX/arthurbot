package dev.mibot.core.security

import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Where a bearer/API-key header may be attached.
 *
 * HTTPS is always allowed. Cleartext `http://` is only allowed when the host is the device's own
 * trusted-local boundary. The current allowed set is:
 *
 * - names: `localhost`, `*.localhost` and `*.local`;
 * - IPv4: loopback `127.0.0.0/8`; RFC1918 `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`;
 *   link-local `169.254.0.0/16`; and CGNAT/Tailscale `100.64.0.0/10`;
 * - IPv6: loopback `::1`; link-local `fe80::/10`; unique-local `fc00::/7`.
 *
 * IPv4 octets must be plain decimal without leading zeros (so `0127.0.0.1` cannot be read as
 * `127.0.0.1` by a different parser), and IPv6 literals are parsed with [InetAddress] and checked
 * by address bytes rather than by textual prefixes. `EspLocalEndpoint.parse` delegates to this
 * policy, so the ESP credential-bearing host set is exactly this one.
 *
 * This broad set is for the robot's own LAN credentials. A cloud API key uses the stricter
 * [allowsCloudApiKey]: `https` anywhere, cleartext only to loopback.
 */
object HttpBearerPolicy {
    fun allows(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.host.isNullOrBlank()) return false
        return when (uri.scheme?.lowercase()) {
            "https" -> true
            "http" -> isTrustedLocalHost(uri.host)
            else -> false
        }
    }

    /**
     * Stricter policy for a **cloud API key** (Brain provider / its connectivity probe).
     *
     * A cloud key is not a LAN credential: the ESP/host token policy above may trust RFC1918,
     * link-local, CGNAT/Tailscale and mDNS addresses because those are the robot's own trusted-local
     * boundary. A Brain endpoint is a remote model service, so cleartext `http://` is allowed only to
     * loopback (`localhost`, `*.localhost`, `127.0.0.0/8`, `::1`). Any other host must use `https`.
     */
    fun allowsCloudApiKey(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.host.isNullOrBlank()) return false
        return when (uri.scheme?.lowercase()) {
            "https" -> true
            "http" -> isLoopbackHost(uri.host)
            else -> false
        }
    }

    /** The loopback-only host set for [allowsCloudApiKey]; `.local` LAN names are deliberately excluded. */
    fun isLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim().removeSurrounding("[", "]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".localhost")) {
            return isUsableMdnsPrefix(host.substringBeforeLast('.'))
        }
        if (host.contains(':')) {
            val literal = host.substringBefore('%')
            if (literal.isEmpty() || literal.any { it !in "0123456789abcdef:." }) return false
            val address = runCatching { InetAddress.getByName(literal) }.getOrNull() ?: return false
            return address.isLoopbackAddress
        }
        val octets = strictIpv4Octets(host) ?: return false
        return octets[0] == 127
    }

    fun isTrustedLocalHost(rawHost: String): Boolean {
        val host = rawHost.trim().removeSurrounding("[", "]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost") return true
        if (host.endsWith(".localhost") || host.endsWith(".local")) {
            // `.local`/`.localhost` with an empty label (".local", "..local") is not an mDNS name.
            return isUsableMdnsPrefix(host.substringBeforeLast('.'))
        }
        if (host.contains(':')) {
            // Validate the literal before any resolver call: a "host:port"-shaped value such as
            // "bad:host" must fail closed here instead of falling back to a DNS lookup. The optional
            // `%zone` suffix is ignored for the character check and for the address lookup.
            val literal = host.substringBefore('%')
            if (literal.isEmpty() || literal.any { it !in "0123456789abcdef:." }) return false
            val address = runCatching { InetAddress.getByName(literal) }.getOrNull() ?: return false
            if (address !is Inet6Address) return false
            return address.isLoopbackAddress || address.isLinkLocalAddress || isUniqueLocal(address)
        }
        val octets = strictIpv4Octets(host) ?: return false
        return octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 169 && octets[1] == 254) ||
            (octets[0] == 100 && octets[1] in 64..127)
    }

    /** An mDNS prefix (`mibot9` in `mibot9.local`): non-empty, no empty label, ASCII only. */
    private fun isUsableMdnsPrefix(prefix: String): Boolean =
        prefix.isNotEmpty() && !prefix.startsWith('.') && !prefix.endsWith('.') &&
            prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }

    /** Strict dotted-decimal only: four 0..255 octets, no sign, whitespace or leading zeros. */
    private fun strictIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[index] = value
        }
        return octets
    }

    /** `fc00::/7` (fc00:0000:: through fdff:ffff::). */
    private fun isUniqueLocal(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
    }
}
