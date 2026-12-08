package dev.mibot.host.ws

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WsCodecTest {

    @Test
    fun `handshake accepts key matches the RFC 6455 example`() {
        // RFC 6455 section 1.3 / 4.2.2 published vector.
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsCodec.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun `a masked client frame is unmasked correctly`() {
        val payload = "hello host".toByteArray()
        val frame = WsCodec.readFrame(ByteArrayInputStream(masked(WsCodec.OP_TEXT, payload)))
        assertEquals(WsCodec.OP_TEXT, frame!!.opcode)
        assertContentEquals(payload, frame.payload)
        assertEquals(true, frame.fin)
    }

    @Test
    fun `an unmasked client frame is a protocol error`() {
        assertFailsWith<WsProtocolException> {
            WsCodec.readFrame(ByteArrayInputStream(WsCodec.encode(WsCodec.OP_TEXT, "x".toByteArray())))
        }
    }

    @Test
    fun `reserved bits are rejected`() {
        val frame = masked(WsCodec.OP_TEXT, "x".toByteArray())
        frame[0] = (frame[0].toInt() or 0x40).toByte()
        assertFailsWith<WsProtocolException> { WsCodec.readFrame(ByteArrayInputStream(frame)) }
    }

    @Test
    fun `an unknown opcode is rejected`() {
        val frame = masked(0x3, "x".toByteArray())
        assertFailsWith<WsProtocolException> { WsCodec.readFrame(ByteArrayInputStream(frame)) }
    }

    @Test
    fun `oversized frames are refused instead of buffered`() {
        val frame = masked(WsCodec.OP_TEXT, ByteArray(300))
        assertFailsWith<WsProtocolException> { WsCodec.readFrame(ByteArrayInputStream(frame), maxPayload = 256) }
    }

    @Test
    fun `a fragmented control frame is refused`() {
        val ping = masked(WsCodec.OP_PING, ByteArray(0), fin = false)
        assertFailsWith<WsProtocolException> { WsCodec.readFrame(ByteArrayInputStream(ping)) }
    }

    @Test
    fun `a clean end of stream reads as null`() {
        assertNull(WsCodec.readFrame(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun `truncated frames report truncation rather than an empty message`() {
        val frame = masked(WsCodec.OP_TEXT, "hello".toByteArray())
        assertFailsWith<EOFException> { WsCodec.readFrame(ByteArrayInputStream(frame.copyOf(frame.size - 2))) }
        assertFailsWith<EOFException> { WsCodec.readFrame(ByteArrayInputStream(frame.copyOf(1))) }
    }

    @Test
    fun `server frames are unmasked`() {
        val bytes = WsCodec.encode(WsCodec.OP_TEXT, "abc".toByteArray())
        assertEquals(0, bytes[1].toInt() and 0x80)
        assertEquals(3, bytes[1].toInt() and 0x7F)
        assertEquals(0x80 or WsCodec.OP_TEXT, bytes[0].toInt() and 0xFF)
    }

    @Test
    fun `all three length forms are read back`() {
        val small = ByteArray(5) { 1 }
        assertContentEquals(small, WsCodec.readFrame(ByteArrayInputStream(masked(WsCodec.OP_TEXT, small)))!!.payload)

        val medium = ByteArray(200) { 7 }
        val mediumFrame = masked(WsCodec.OP_TEXT, medium)
        assertEquals(126, mediumFrame[1].toInt() and 0x7F)
        assertContentEquals(medium, WsCodec.readFrame(ByteArrayInputStream(mediumFrame))!!.payload)

        val large = ByteArray(70_000) { 9 }
        val largeFrame = masked(WsCodec.OP_TEXT, large)
        assertEquals(127, largeFrame[1].toInt() and 0x7F)
        assertContentEquals(large, WsCodec.readFrame(ByteArrayInputStream(largeFrame), maxPayload = 70_000)!!.payload)
    }

    @Test
    fun `close frames carry their code`() {
        val bytes = WsCodec.close(1002, "protocol error")
        assertEquals(0x80 or WsCodec.OP_CLOSE, bytes[0].toInt() and 0xFF)
        assertEquals(0, bytes[1].toInt() and 0x80)
        assertEquals(1002, ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF))
        // And a client close frame decodes back to the same code.
        val decoded = WsCodec.readFrame(ByteArrayInputStream(masked(WsCodec.OP_CLOSE, bytes.copyOfRange(2, bytes.size))))!!
        assertEquals(WsCodec.OP_CLOSE, decoded.opcode)
        assertEquals(1002, ((decoded.payload[0].toInt() and 0xFF) shl 8) or (decoded.payload[1].toInt() and 0xFF))
    }

    @Test
    fun `a ping payload survives the round trip through a masked frame`() {
        val payload = "keepalive".toByteArray()
        val decoded = WsCodec.readFrame(ByteArrayInputStream(masked(WsCodec.OP_PING, payload)))!!
        assertEquals(WsCodec.OP_PING, decoded.opcode)
        assertContentEquals(payload, decoded.payload)
    }

    /** Builds the frame a conforming client would send: masked, with an arbitrary non-zero key. */
    private fun masked(
        opcode: Int,
        payload: ByteArray,
        fin: Boolean = true,
        key: ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0x00) or opcode)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                out.write(0x80 or 126)
                out.write((payload.size ushr 8) and 0xFF); out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) out.write(((payload.size.toLong() ushr shift) and 0xFF).toInt())
            }
        }
        out.write(key)
        payload.forEachIndexed { i, b -> out.write(b.toInt() xor key[i % 4].toInt()) }
        return out.toByteArray()
    }
}
