package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** A Tailscale IP does not appear in mDNS; manual Host connection must accept its URL. */
class RemoteHostAddressTest {
    @Test fun acceptsTailscaleIpAndSavedHostUrl() {
        assertEquals("http://100.87.136.10:18312", RemoteHostAddress.normalize("100.87.136.10:18312"))
        assertEquals("http://100.87.136.10:18312", RemoteHostAddress.normalize(" http://100.87.136.10:18312/ "))
        assertEquals("http://100.87.136.10:18312", RemoteHostAddress.normalize("100.87.136.10"))
    }

    @Test fun acceptsCopiedHealthUrlWithoutLeakingThePath() {
        assertEquals("http://100.87.136.10:18312",
            RemoteHostAddress.normalize("http://100.87.136.10:18312/api/v1/health"))
    }

    @Test fun supportsIpv6AndMagicDnsHostNames() {
        assertEquals("http://[fd7a:115c:a1e0::2]:18312",
            RemoteHostAddress.normalize("[fd7a:115c:a1e0::2]:18312"))
        assertEquals("http://xiaomi-9:18312", RemoteHostAddress.normalize("xiaomi-9"))
    }

    @Test fun rejectsUnexpectedPathsSchemesCredentialsAndQueries() {
        listOf(
            "", "ftp://100.87.136.10:18312", "https://100.87.136.10:18312",
            "http://user:pass@100.87.136.10:18312",
            "http://100.87.136.10:18312/api/v1/command",
            "100.87.136.10:18312/?token=secret",
            "100.87.136.10:18312/#section",
            "not a host", "http://",
        ).forEach { assertNull(it, RemoteHostAddress.normalize(it)) }
    }

    @Test fun refusesAPublicHostOverCleartextBecauseTheBearerWouldLeak() {
        listOf("example.com:18312", "http://evil.example.com:18312", "8.8.8.8:18312")
            .forEach { assertNull(it, RemoteHostAddress.normalize(it)) }
    }

    @Test fun refusesPublicIpv6LiteralsEvenWithoutADot() {
        listOf(
            "[2001:4860:4860::8888]:18312",
            "http://[2001:4860:4860::8888]",
            "http://[2001:db8::1]:18312",
            "[::ffff:8.8.8.8]:18312",
            "http://8.8.4.4:18312",
            "public.example.com",
        ).forEach { assertNull(it, RemoteHostAddress.normalize(it)) }
    }

    @Test fun keepsTailscaleRfc1918MdnsAndSingleLabelNames() {
        listOf(
            "100.87.136.10:18312",
            "10.1.2.3:18312",
            "172.16.1.2:18312",
            "192.168.1.5:18312",
            "169.254.1.2:18312",
            "mibot9.local:18312",
            "localhost:18312",
            "[fd00::1]:18312",
            "[fe80::1]:18312",
            "xiaomi-9",
            "mibot9",
        ).forEach { host -> assertNotNull(host, RemoteHostAddress.normalize(host)) }
    }

    @Test fun refusesIntegerAndHexIpv4FormsThatInetAtonWouldResolve() {
        listOf(
            "134744072:18312",          // inet_aton 32-bit form of 8.8.8.8
            "0x08080808:18312",         // hex form of 8.8.8.8
            "010010010010:18312",       // octal 4-part form of 8.8.8.8
            "http://134744072",
            "http://0x7f000001",
        ).forEach { assertNull(it, RemoteHostAddress.normalize(it)) }
    }

    @Test fun pairingClientDoesNotFollowRedirectsBecauseItCarriesTheHostBearer() {
        val client = lanPairingHttpClient()
        assertFalse("OkHttp default would replay the Host bearer to a redirect target",
            client.followRedirects)
        assertFalse("HTTPS redirects would do the same", client.followSslRedirects)
    }
}
