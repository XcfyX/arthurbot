package dev.mibot.host.http

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpCodecTest {

    @Test
    fun `a simple GET parses with a lower cased header map and query`() {
        val raw = "GET /api/v1/telemetry?intervalMs=250&x=1 HTTP/1.1\r\nAuthorization: Bearer abc\r\nHost: x\r\n\r\n"
        val request = HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024)!!
        assertEquals("GET", request.method)
        assertEquals("/api/v1/telemetry", request.path)
        assertEquals("250", request.query["intervalMs"])
        assertEquals("1", request.query["x"])
        assertEquals("Bearer abc", request.header("authorization"))
        assertEquals(0, request.body.size)
    }

    @Test
    fun `a POST body is read exactly by content length`() {
        val body = """{"v":1,"cmdId":"a","cmd":{"type":"STOP"}}"""
        val raw = "POST /api/v1/command HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val request = HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 4096)!!
        assertEquals("POST", request.method)
        assertEquals(body, String(request.body))
    }

    @Test
    fun `a clean end of stream returns null`() {
        assertNull(HttpCodec.readRequest(ByteArrayInputStream(ByteArray(0)), 1024))
    }

    @Test
    fun `a truncated header block is an error not an empty request`() {
        val raw = "GET /x HTTP/1.1\r\nHost: y\r\n"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024) }
    }

    @Test
    fun `a malformed request line is refused`() {
        val raw = "GET/x HTTP/1.1\r\n\r\n"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024) }
    }

    @Test
    fun `chunked bodies are refused rather than mis-framed`() {
        val raw = "POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024) }
    }

    @Test
    fun `duplicate content length is refused so the body length is never ambiguous`() {
        val raw = "POST /x HTTP/1.1\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\nab"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024) }
    }

    @Test
    fun `an oversized declared body is refused before it is buffered`() {
        val raw = "POST /x HTTP/1.1\r\nContent-Length: 5000\r\n\r\n"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024) }
    }

    @Test
    fun `a per-path body limit widens the config bound but keeps control capped`() {
        val body = "x".repeat(2_000)
        val limits: (String) -> Int = { path -> if (path == "/api/config") 4_096 else 1_024 }
        val configRaw = "POST /api/config HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val config = HttpCodec.readRequest(ByteArrayInputStream(configRaw.toByteArray()), 1_024, limits)!!
        assertEquals(2_000, config.body.size)

        val commandRaw = "POST /api/v1/command HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val error = assertFailsWith<HttpProtocolException> {
            HttpCodec.readRequest(ByteArrayInputStream(commandRaw.toByteArray()), 4_096, limits)
        }
        assertEquals("/api/v1/command", error.path, "the rejected route family must be identifiable")
    }

    @Test
    fun `a header block over the cap is refused`() {
        val filler = "X-Pad: " + "a".repeat(9000)
        val raw = "GET /x HTTP/1.1\r\n$filler\r\n\r\n"
        assertFailsWith<HttpProtocolException> { HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 4096) }
    }

    @Test
    fun `a response carries a length, no-store and a single content type`() {
        val out = ByteArrayOutputStream()
        HttpCodec.writeResponse(out, HttpResponse.json(401, """{"v":1,"error":"UNAUTHORIZED"}"""))
        val text = out.toString(Charsets.ISO_8859_1.name())
        assertTrue(text.startsWith("HTTP/1.1 401 Unauthorized\r\n"))
        assertTrue(text.contains("Content-Type: application/json; charset=utf-8\r\n"))
        assertTrue(text.contains("Cache-Control: no-store\r\n"))
        assertTrue(text.contains("Content-Length: 30\r\n"), text)
        assertTrue(text.endsWith("""{"v":1,"error":"UNAUTHORIZED"}"""))
    }

    @Test
    fun `a bodyless response still advertises a zero length`() {
        val out = ByteArrayOutputStream()
        HttpCodec.writeResponse(out, HttpResponse.empty(200))
        val text = out.toString(Charsets.ISO_8859_1.name())
        assertTrue(text.contains("Content-Length: 0\r\n"))
        assertTrue(!text.contains("Content-Type"))
    }

    @Test
    fun `headers after the body terminator are not part of the body`() {
        val raw = "POST /x HTTP/1.1\r\nContent-Length: 2\r\n\r\nabEXTRA"
        val request = HttpCodec.readRequest(ByteArrayInputStream(raw.toByteArray()), 1024)!!
        assertContentEquals("ab".toByteArray(), request.body)
    }
}
