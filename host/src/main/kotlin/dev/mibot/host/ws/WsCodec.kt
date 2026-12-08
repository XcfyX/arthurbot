package dev.mibot.host.ws

import dev.mibot.host.protocol.HostProtocol
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** A decoded WebSocket frame. Control frames never carry a payload above 125 bytes. */
data class WsFrame(val opcode: Int, val payload: ByteArray, val fin: Boolean)

class WsProtocolException(message: String) : Exception(message)

/**
 * Minimal RFC 6455 codec: just the parts a text-only, LAN-scoped host needs.
 *
 * Deliberately not a general WebSocket library. It enforces the rules that matter for safety here —
 * no extension bits, no oversized frames, no fragmented control frames, mandatory client masking —
 * and rejects anything else with a protocol error rather than guessing. That keeps the surface small
 * enough to be covered by offline unit tests, which is why the module carries no transport
 * dependency.
 */
object WsCodec {
    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    /** `Sec-WebSocket-Accept` for the handshake. */
    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest((clientKey.trim() + HostProtocol.WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(bytes)
    }

    /**
     * Reads exactly one frame. Returns null at a clean EOF before any byte of a frame.
     *
     * @throws WsProtocolException on any framing violation
     * @throws EOFException if the stream ends inside a frame
     */
    fun readFrame(input: InputStream, maxPayload: Int = HostProtocol.MAX_MESSAGE_BYTES): WsFrame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) throw EOFException("truncated frame header")

        val fin = first and 0x80 != 0
        if (first and 0x70 != 0) throw WsProtocolException("reserved bits set")
        val opcode = first and 0x0F
        val masked = second and 0x80 != 0
        if (!masked) throw WsProtocolException("client frames must be masked")

        val control = opcode >= 0x8
        if (control && !fin) throw WsProtocolException("control frames must not be fragmented")
        if (opcode !in setOf(OP_CONTINUATION, OP_TEXT, OP_BINARY, OP_CLOSE, OP_PING, OP_PONG)) {
            throw WsProtocolException("unknown opcode $opcode")
        }

        val lengthByte = second and 0x7F
        val length = when (lengthByte) {
            126 -> readUnsigned(input, 2)
            127 -> {
                val value = readLong(input)
                if (value < 0) throw WsProtocolException("payload length high bit set")
                value
            }
            else -> lengthByte.toLong()
        }
        if (control && length > 125) throw WsProtocolException("control frame payload too large")
        if (length > maxPayload) throw WsProtocolException("frame exceeds $maxPayload bytes")
        if (length > Int.MAX_VALUE) throw WsProtocolException("frame too large to buffer")

        val mask = ByteArray(4)
        readFully(input, mask)
        val payload = ByteArray(length.toInt())
        readFully(input, payload)
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return WsFrame(opcode, payload, fin)
    }

    /**
     * Encodes a single final, unmasked frame. The host is a server, so it never masks: RFC 6455
     * requires masking only from clients, and a masked server frame would be a protocol violation.
     */
    fun encode(opcode: Int, payload: ByteArray): ByteArray {
        val length = payload.size
        val header = ArrayList<Byte>(14)
        header.add((0x80 or opcode).toByte())
        when {
            length < 126 -> header.add(length.toByte())
            length <= 0xFFFF -> {
                header.add(126.toByte())
                header.add(((length ushr 8) and 0xFF).toByte()); header.add((length and 0xFF).toByte())
            }
            else -> {
                header.add(127.toByte())
                for (shift in 56 downTo 0 step 8) header.add(((length.toLong() ushr shift) and 0xFF).toByte())
            }
        }
        val out = ByteArray(header.size + length)
        header.forEachIndexed { i, b -> out[i] = b }
        System.arraycopy(payload, 0, out, header.size, length)
        return out
    }

    fun text(payload: String) = encode(OP_TEXT, payload.toByteArray(Charsets.UTF_8))
    fun ping() = encode(OP_PING, ByteArray(0))
    fun pong(payload: ByteArray) = encode(OP_PONG, payload)

    fun close(code: Int, reason: String): ByteArray {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8).let { if (it.size > 123) it.copyOf(123) else it }
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code ushr 8) and 0xFF).toByte()
        payload[1] = (code and 0xFF).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        return encode(OP_CLOSE, payload)
    }

    fun write(output: OutputStream, bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    private fun readUnsigned(input: InputStream, bytes: Int): Long {
        var value = 0L
        repeat(bytes) {
            val b = input.read()
            if (b < 0) throw EOFException("truncated length")
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun readLong(input: InputStream): Long {
        var value = 0L
        repeat(8) {
            val b = input.read()
            if (b < 0) throw EOFException("truncated length")
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) throw EOFException("truncated frame body")
            offset += read
        }
    }
}
