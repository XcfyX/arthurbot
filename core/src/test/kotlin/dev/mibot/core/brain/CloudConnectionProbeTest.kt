package dev.mibot.core.brain

import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.*

/**
 * 连通性探测的四类可读错误：401、404、超时、连不上。
 *
 * 用本机 [ServerSocket] 做假 provider，因此不需要 Android 运行时，也不需要网络出口。
 */
class CloudConnectionProbeTest {

    private fun fakeServer(
        status: Int,
        handle: (String) -> Unit = {},
    ): Pair<ServerSocket, String> {
        val server = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use { s ->
                        val input = s.getInputStream()
                        // Read the header block raw (never a BufferedReader, which would swallow body
                        // bytes into its own buffer and deadlock the Content-Length read below).
                        val head = java.io.ByteArrayOutputStream()
                        var matched = 0
                        while (matched < 4) {
                            val b = input.read()
                            if (b < 0) break
                            head.write(b)
                            matched = when {
                                matched == 0 && b == '\r'.code -> 1
                                matched == 1 && b == '\n'.code -> 2
                                matched == 2 && b == '\r'.code -> 3
                                matched == 3 && b == '\n'.code -> 4
                                b == '\r'.code -> 1
                                else -> 0
                            }
                        }
                        val headerText = head.toString(Charsets.ISO_8859_1)
                        val requestLine = headerText.lineSequence().firstOrNull().orEmpty()
                        val length = headerText.lineSequence()
                            .firstOrNull { it.lowercase().startsWith("content-length:") }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        if (length > 0) {
                            val body = ByteArray(length)
                            var offset = 0
                            while (offset < length) {
                                val read = input.read(body, offset, length - offset)
                                if (read < 0) break
                                offset += read
                            }
                        }
                        handle(requestLine)
                        val body = """{"error":{"message":"synthetic"}}""".toByteArray(Charsets.UTF_8)
                        val statusText = when (status) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Status" }
                        val out = s.getOutputStream()
                        out.write(("HTTP/1.1 $status $statusText\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }
        return server to base
    }

    @Test fun `401 is reported as an authentication failure`() {
        val (server, base) = fakeServer(401)
        try {
            val result = CloudConnectionProbe.probe(base, "gpt-x", "sk-test-key", timeoutMs = 2_000)
            assertFalse(result.ok)
            assertEquals(401, result.statusCode)
            assertTrue(result.message.contains("认证失败"), result.message)
            assertTrue(result.latencyMs in 0 until 2_000,
                "a real round trip must report a measured latency inside the probe timeout: ${result.latencyMs}")
        } finally {
            server.close()
        }
    }

    @Test fun `404 is reported as a missing endpoint, not a network error`() {
        val (server, base) = fakeServer(404)
        try {
            val result = CloudConnectionProbe.probe(base, "gpt-x", "sk-test-key", timeoutMs = 2_000)
            assertFalse(result.ok)
            assertEquals(404, result.statusCode)
            assertTrue(result.message.contains("接口不存在"), result.message)
        } finally {
            server.close()
        }
    }

    @Test fun `a 200 answer succeeds and the key never appears in the message`() {
        val (server, base) = fakeServer(200)
        try {
            val result = CloudConnectionProbe.probe(base, "gpt-x", "sk-super-secret-value", timeoutMs = 2_000)
            assertTrue(result.ok, result.message)
            assertEquals(200, result.statusCode)
            assertFalse(result.message.contains("sk-super-secret-value"))
        } finally {
            server.close()
        }
    }

    @Test fun `an unreachable port is reported as a connection failure`() {
        // Bind then close: the port is very unlikely to be listening again.
        val port = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val result = CloudConnectionProbe.probe("http://127.0.0.1:$port", "gpt-x", "sk-test", timeoutMs = 1_000)
        assertFalse(result.ok)
        assertNull(result.statusCode)
        assertTrue(result.message.isNotBlank())
        assertFalse(result.message.contains("sk-test"))
    }

    @Test fun `a silent server is reported as a timeout`() {
        val server = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        try {
            // Never accept: the client connects, writes, and waits for a response that never comes.
            val started = System.nanoTime()
            val result = CloudConnectionProbe.probe(base, "gpt-x", "sk-test", timeoutMs = 1_000)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertFalse(result.ok)
            assertTrue(result.message.contains("超时"), result.message)
            assertTrue(elapsed < 5_000, "probe must honour its timeout, took ${elapsed}ms")
        } finally {
            server.close()
        }
    }

    @Test fun `an invalid base url is refused before any request`() {
        val result = CloudConnectionProbe.probe("ftp://10.0.0.5/v1", "gpt-x", "sk-test")
        assertFalse(result.ok)
        assertNull(result.statusCode)
        assertTrue(result.message.contains("地址无效"), result.message)
    }

    @Test fun `a public cleartext host never receives the api key`() {
        val result = CloudConnectionProbe.probe("http://example.com/v1", "gpt-x", "sk-super-secret", timeoutMs = 1_000)
        assertFalse(result.ok)
        assertNull(result.statusCode)
        assertTrue(result.message.contains("未发送密钥"), result.message)
        assertFalse(result.message.contains("sk-super-secret"), result.message)
    }

    @Test fun `a cleartext LAN host never receives the cloud api key either`() {
        // The ESP/host token policy trusts RFC1918 addresses, but a cloud Brain key must not travel
        // cleartext over Wi-Fi: this probe refuses before opening a socket.
        for (base in listOf("http://192.168.1.9/v1", "http://10.0.0.5:8080/v1", "http://mibot9.local:8080/v1")) {
            val result = CloudConnectionProbe.probe(base, "gpt-x", "sk-lan-secret", timeoutMs = 1_000)
            assertFalse(result.ok, base)
            assertNull(result.statusCode, base)
            assertTrue(result.message.contains("未发送密钥"), result.message)
            assertFalse(result.message.contains("sk-lan-secret"), result.message)
        }
    }

    @Test fun `a redirect is not followed and never reaches another host`() {
        val target = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val targetHits = java.util.concurrent.atomic.AtomicInteger()
        thread(isDaemon = true) {
            while (!target.isClosed) {
                val socket = runCatching { target.accept() }.getOrNull() ?: break
                targetHits.incrementAndGet()
                socket.close()
            }
        }
        val redirector = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val targetUrl = "http://127.0.0.1:${target.localPort}/should-not-be-called"
        thread(isDaemon = true) {
            while (!redirector.isClosed) {
                val socket = runCatching { redirector.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use { s ->
                        runCatching {
                            s.soTimeout = 2_000
                            val input = s.getInputStream()
                            var requestLine = ""
                            var length = 0
                            while (true) {
                                val line = readAsciiLine(input) ?: break
                                if (requestLine.isEmpty()) requestLine = line
                                if (line.isEmpty()) break
                                if (line.lowercase().startsWith("content-length:")) {
                                    length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                }
                            }
                            var remaining = length
                            while (remaining > 0) {
                                val read = input.read(ByteArray(remaining))
                                if (read < 0) break
                                remaining -= read
                            }
                            s.getOutputStream().write(
                                "HTTP/1.1 302 Found\r\nLocation: $targetUrl\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        try {
            val result = CloudConnectionProbe.probe(
                "http://127.0.0.1:${redirector.localPort}", "gpt-x", "sk-redirect-secret", timeoutMs = 2_000,
            )
            assertFalse(result.ok)
            assertEquals(302, result.statusCode)
            assertFalse(result.message.contains("sk-redirect-secret"), result.message)
            Thread.sleep(200)
            assertEquals(0, targetHits.get(), "redirect target must not be contacted")
        } finally {
            redirector.close()
            target.close()
        }
    }

    private fun readAsciiLine(input: java.io.InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (line.isEmpty()) null else line.toString()
            if (b == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(b.toChar())
        }
    }
}
