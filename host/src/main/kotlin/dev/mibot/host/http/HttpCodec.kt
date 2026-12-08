package dev.mibot.host.http

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder

/** A parsed HTTP/1.1 request. Header names are lower-cased. */
data class HttpRequest(
    val method: String,
    val target: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    /** Never print the Authorization header or a `?token=…` query in a log/toString. */
    override fun toString(): String = buildString {
        append("HttpRequest(method=").append(method)
        append(", target=").append(dev.mibot.core.security.Redaction.text(target))
        append(", headers={").append(dev.mibot.core.security.Redaction.headers(headers)).append('}')
        append(", bodyBytes=").append(body.size).append(')')
    }
}

data class HttpResponse(
    val status: Int,
    val contentType: String? = "application/json; charset=utf-8",
    val body: ByteArray = ByteArray(0),
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    companion object {
        fun json(status: Int, body: String) = HttpResponse(status, "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8))
        fun empty(status: Int) = HttpResponse(status, null, ByteArray(0))
    }
}

/**
 * Blocking HTTP/1.1 reader/writer with the smallest set of rules that still rejects anything
 * ambiguous: a capped header block, a capped body, `Content-Length` only (never
 * `Transfer-Encoding`), and a request line that must be well formed.
 *
 * The host is a LAN service for a handful of consoles, so a request either fits these bounds or it
 * is refused — there is no chunked or pipelined mode to get subtly wrong.
 */
object HttpCodec {
    private const val MAX_HEADER_BYTES = 8 * 1024
    private const val MAX_HEADER_COUNT = 64
    private const val CR = '\r'.code.toByte()
    private const val LF = '\n'.code.toByte()

    /**
     * Reads one request. Returns null at a clean EOF before the request line.
     *
     * [bodyLimitFor] lets one listener apply a different bound per route family: the merged host
     * serves control commands (16 KiB) and the config page (64 KiB) on the same port.
     *
     * @throws HttpProtocolException when the request is malformed or exceeds a bound
     */
    fun readRequest(input: InputStream, maxBodyBytes: Int, bodyLimitFor: ((String) -> Int)? = null): HttpRequest? {
        val headerBytes = readHeaderBlock(input) ?: return null
        val headerText = String(headerBytes, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw HttpProtocolException("empty request")
        val startLine = lines.first().split(" ")
        if (startLine.size != 3) throw HttpProtocolException("malformed request line")
        val (method, target, version) = startLine
        if (!version.startsWith("HTTP/1.")) throw HttpProtocolException("unsupported HTTP version")
        if (lines.size - 1 > MAX_HEADER_COUNT) throw HttpProtocolException("too many headers")

        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf(':')
            if (separator <= 0) throw HttpProtocolException("malformed header")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            // Duplicate header fields would make Content-Length ambiguous; refuse rather than merge.
            if (headers.put(name, value) != null) throw HttpProtocolException("duplicate header $name")
        }
        if (headers.containsKey("transfer-encoding")) throw HttpProtocolException("transfer-encoding is not supported")

        val rawPath = target.substringBefore('?')
        val lengthText = headers["content-length"]
        val length = when {
            lengthText == null -> 0
            !lengthText.matches(Regex("[0-9]{1,9}")) -> throw HttpProtocolException("malformed content-length", rawPath)
            else -> lengthText.toInt()
        }
        val limit = bodyLimitFor?.invoke(rawPath) ?: maxBodyBytes
        if (length > limit) throw HttpProtocolException("body exceeds $limit bytes", rawPath)
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read < 0) throw HttpProtocolException("truncated body", rawPath)
            offset += read
        }

        val query = target.substringAfter('?', "")
            .split('&')
            .filter { it.isNotBlank() }
            .associate { pair ->
                val key = pair.substringBefore('=')
                val value = pair.substringAfter('=', "")
                URLDecoder.decode(key, Charsets.UTF_8) to URLDecoder.decode(value, Charsets.UTF_8)
            }
        return HttpRequest(method.uppercase(), target, rawPath, query, headers, body)
    }

    fun writeResponse(output: OutputStream, response: HttpResponse) {
        val reason = reasonPhrase(response.status)
        val head = StringBuilder("HTTP/1.1 ${response.status} $reason\r\n")
        response.contentType?.let { head.append("Content-Type: $it\r\n") }
        head.append("Content-Length: ${response.body.size}\r\n")
        head.append("Cache-Control: no-store\r\n")
        response.extraHeaders.forEach { (name, value) -> head.append("$name: $value\r\n") }
        head.append("Connection: close\r\n\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (response.body.isNotEmpty()) output.write(response.body)
        output.flush()
    }

    fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    /** Reads up to and including the CRLFCRLF terminator; null if the stream closed first. */
    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream(256)
        var matched = 0
        while (true) {
            val read = input.read()
            if (read < 0) return if (buffer.size() == 0 && matched == 0) null else throw HttpProtocolException("truncated headers")
            buffer.write(read)
            if (buffer.size() > MAX_HEADER_BYTES) throw HttpProtocolException("header block exceeds $MAX_HEADER_BYTES bytes")
            val b = read.toByte()
            matched = when {
                matched == 0 && b == CR -> 1
                matched == 1 && b == LF -> 2
                matched == 2 && b == CR -> 3
                matched == 3 && b == LF -> 4
                b == CR -> 1
                else -> 0
            }
            if (matched == 4) {
                val bytes = buffer.toByteArray()
                return bytes.copyOf(bytes.size - 4)
            }
        }
    }
}

/**
 * [path] is set once the request target is known, so a caller serving more than one route family
 * can answer a rejected body in that family's error shape (the page uses `ok`/`error`, consoles use
 * `v`/`error`). It stays null for malformed headers or request lines.
 */
class HttpProtocolException(message: String, val path: String? = null) : Exception(message)
