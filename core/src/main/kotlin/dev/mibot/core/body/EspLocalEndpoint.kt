package dev.mibot.core.body

import dev.mibot.core.security.HttpBearerPolicy
import java.net.URI

/**
 * Dynamic ESP addresses require app HTTP support; every credential-bearing endpoint is local-only.
 *
 * The accepted host set is exactly [HttpBearerPolicy.isTrustedLocalHost]: localhost/`*.localhost`/
 * `*.local` names, RFC1918 + link-local + CGNAT IPv4, and loopback/link-local/ULA IPv6. There is no
 * longer a separate ESP-specific set; this parse delegates to the shared policy before connecting.
 */
object EspLocalEndpoint {
    fun parse(host: String, token: String): String? {
        val input = host.trim()
        val uri = runCatching { URI(if (input.startsWith("http://")) input else "http://$input") }.getOrNull() ?: return null
        val name = uri.host?.removeSurrounding("[", "]")?.lowercase().orEmpty()
        val local = HttpBearerPolicy.isTrustedLocalHost(name)
        if (uri.scheme != "http" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null ||
            !local || uri.fragment != null || uri.path !in listOf("", "/") || uri.port !in -1..65535 || uri.port == 0 ||
            token.isBlank() || token.length > 64 || token.any { it.code !in 33..126 }) return null
        return "http://${uri.rawAuthority}"
    }
}
