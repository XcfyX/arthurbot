package dev.mibot.core

import dev.mibot.core.body.EspLocalEndpoint
import org.junit.Assert.*
import org.junit.Test

class EspLocalEndpointTest {
    @Test fun localDiscoveredAndManualAddressesAreSupported() {
        for (host in listOf("192.168.137.190", "10.1.2.3:80", "172.16.1.2", "mibot9.local", "localhost:18311", "[fe80::1]:80", "[fd00::1]:80"))
            assertNotNull(host, EspLocalEndpoint.parse(host, "fixture-only"))
        assertEquals("http://192.168.1.2:80", EspLocalEndpoint.parse(" http://192.168.1.2:80/ ", "fixture-only"))
    }
    @Test fun publicCredentialEmbeddedAndNonRootUrlsAreRejectedBeforeRequest() {
        for (host in listOf("example.com", "8.8.8.8", "172.32.1.2", "192.169.1.2", "https://mibot.local", "user@mibot.local", "mibot.local/path", "mibot.local?token=x", "mibot.local#fragment", "mibot.local:0", "mibot.local:65536"))
            assertNull(host, EspLocalEndpoint.parse(host, "fixture-only"))
    }
    @Test fun malformedOrHeaderInjectedCredentialNeverOpensConnection() {
        for (token in listOf("", " ", "x".repeat(65), "abc\r\nAuthorization:evil", "非ASCII"))
            assertNull(EspLocalEndpoint.parse("192.168.1.2", token))
    }
}
