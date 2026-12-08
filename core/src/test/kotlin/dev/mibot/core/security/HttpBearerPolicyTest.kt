package dev.mibot.core.security

import kotlin.test.*

class HttpBearerPolicyTest {
    @Test fun `cleartext public hosts are refused`() {
        for (url in listOf(
            "http://example.com/v1/chat/completions",
            "http://api.example.com",
            "http://8.8.8.8/v1",
            "http://user:pass@127.0.0.1/v1",
            "ftp://127.0.0.1/v1",
            "not a url",
        )) assertFalse(HttpBearerPolicy.allows(url), url)
    }

    @Test fun `https is always allowed`() {
        assertTrue(HttpBearerPolicy.allows("https://api.example.com/v1/chat/completions"))
        assertTrue(HttpBearerPolicy.allows("https://127.0.0.1/v1"))
    }

    @Test fun `loopback and the existing trusted-local link stay allowed`() {
        for (url in listOf(
            "http://127.0.0.1:11434/v1",
            "http://localhost:8080/v1",
            "http://10.0.0.5:8080/v1",
            "http://192.168.1.2:80",
            "http://172.16.1.2:80",
            "http://169.254.1.2:80",
            "http://100.87.136.10:18312",
            "http://mibot9.local:18312",
            "http://[::1]:8080",
            "http://[fd00::1]:80",
        )) assertTrue(HttpBearerPolicy.allows(url), url)
    }

    @Test fun `IP literals are classified by parsed bytes, not textual prefixes`() {
        // These parse into loopback/link-local/ULA ranges and are allowed.
        for (url in listOf(
            "http://[fd00::1]:80",
            "http://[fe80::1]:80",
            "http://[::1]:80",
        )) assertTrue(HttpBearerPolicy.allows(url), url)

        // `fd::1`, `fe8::1` and `fc::1` are single 16-bit groups (00fd/0fe8/00fc), not fc00::/7
        // or fe80::/10; a textual prefix must not allow them.
        for (url in listOf(
            "http://[fd::1]:80",
            "http://[fe8::1]:80",
            "http://[fc::1]:80",
            "http://[fec0::1]:80",
        )) assertFalse(HttpBearerPolicy.allows(url), url)

        // These must stay refused: public, IPv4-mapped public, and a dotted name that starts with
        // the letters `fd` but is not an IPv6 literal.
        for (url in listOf(
            "http://[2001:4860:4860::8888]:80",
            "http://[2001:db8::1]:80",
            "http://[::ffff:8.8.8.8]:80",
            "http://fd.example.com:80",
            "http://8.8.8.8:80",
            "http://example.com:80",
        )) assertFalse(HttpBearerPolicy.allows(url), url)
    }

    @Test fun `IPv4 octets with leading zeros never alias a private address`() {
        for (url in listOf(
            "http://0127.0.0.1:80",
            "http://010.0.0.1:80",
            "http://0177.0.0.1:80",
            "http://192.0168.0001.0002:80",
            "http://127.0.0.1x:80",
            "http://127.0.0.1.:80",
        )) assertFalse(HttpBearerPolicy.allows(url), url)
    }

    @Test fun `suspect literals fail closed instead of falling back to a DNS lookup`() {
        // A "host:port"-shaped value must not reach InetAddress.getByName (which would try DNS for a
        // non-literal) and must not be trusted.
        for (host in listOf("bad:host", "fd.example.com:80", "example.com:80", ":::", "fc00::zz")) {
            assertFalse(HttpBearerPolicy.isTrustedLocalHost(host), host)
            assertFalse(HttpBearerPolicy.allows("http://$host"), host)
        }
        // Empty mDNS labels are not trusted-local names.
        for (host in listOf(".local", ".localhost", "..local", "..localhost", ".local.local")) {
            assertFalse(HttpBearerPolicy.isTrustedLocalHost(host), host)
        }
    }

    @Test fun `mdns prefixes and scoped literals still pass when they are real names`() {
        for (host in listOf("mibot9.local", "xiaomi-9.local", "a.b.local", "dev.localhost")) {
            assertTrue(HttpBearerPolicy.isTrustedLocalHost(host), host)
        }
        for (host in listOf("fe80::1%wlan0", "[fe80::1%25eth0]", "fd00::1%eth0")) {
            assertTrue(HttpBearerPolicy.isTrustedLocalHost(host), host)
        }
    }

    @Test fun `CGNAT boundary is only 100_64 to 100_127`() {
        assertTrue(HttpBearerPolicy.allows("http://100.64.0.1:80"))
        assertTrue(HttpBearerPolicy.allows("http://100.127.255.254:80"))
        assertFalse(HttpBearerPolicy.allows("http://100.63.255.254:80"))
        assertFalse(HttpBearerPolicy.allows("http://100.128.0.1:80"))
    }

    @Test fun `cloud api keys go to https or loopback only, never cleartext LAN`() {
        // https anywhere is acceptable for a cloud provider.
        for (url in listOf(
            "https://api.example.com/v1/chat/completions",
            "https://192.168.1.2/v1",
            "https://127.0.0.1/v1",
        )) assertTrue(HttpBearerPolicy.allowsCloudApiKey(url), url)

        // Cleartext is only loopback, not the trusted-LAN set that may carry ESP/host tokens.
        for (url in listOf(
            "http://127.0.0.1:11434/v1",
            "http://127.9.9.9:8080/v1",
            "http://localhost:8080/v1",
            "http://dev.localhost:8080/v1",
            "http://[::1]:8080/v1",
        )) assertTrue(HttpBearerPolicy.allowsCloudApiKey(url), url)

        for (url in listOf(
            "http://10.0.0.5:8080/v1",
            "http://192.168.1.2:80",
            "http://172.16.1.2:80",
            "http://169.254.1.2:80",
            "http://100.87.136.10:18312",
            "http://mibot9.local:18312",
            "http://[fd00::1]:80",
            "http://[fe80::1]:80",
            "http://api.example.com/v1/chat/completions",
            "http://8.8.8.8/v1",
            "http://user:pass@127.0.0.1/v1",
            "ftp://127.0.0.1/v1",
            "not a url",
        )) assertFalse(HttpBearerPolicy.allowsCloudApiKey(url), url)
    }

    @Test fun `loopback host set is strict about aliases and neighbouring ranges`() {
        for (host in listOf("localhost", "dev.localhost", "127.0.0.1", "127.255.255.254", "::1", "[::1]")) {
            assertTrue(HttpBearerPolicy.isLoopbackHost(host), host)
        }
        for (host in listOf(
            "127.0.0.1.", "0127.0.0.1", "127.1", "localhost.", ".localhost", "..localhost",
            "128.0.0.1", "192.168.1.2", "mibot9.local", "::ffff:8.8.8.8", "bad:host",
        )) assertFalse(HttpBearerPolicy.isLoopbackHost(host), host)
    }
}
