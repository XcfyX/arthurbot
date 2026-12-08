package dev.mibot.core.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class EspBleOdomNotifyTest {
    private fun packet(seq: Int = 9, sampled: Int = 1000, emitted: Int = 1010, valid: Boolean = true): ByteArray =
        ByteBuffer.allocate(EspBleOdomNotify.SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x9b.toByte()).put(1.toByte()).put((if (valid) 3 else 0).toByte()).put(0.toByte())
            .putInt(456).putInt(7).putInt(seq).putInt(sampled).putInt(emitted)
            .putFloat(12.5f).putFloat(-4f).putFloat(90.25f).array()

    @Test fun decodesEspBootOriginSequenceAndSampleClock() {
        val frame = requireNotNull(EspBleOdomNotify.decode(packet()))
        assertEquals(456L, frame.boot)
        assertEquals(7L, frame.originId)
        assertEquals(9L, frame.sequence)
        assertEquals(1000L, frame.sampledAtMs)
        assertEquals(1010L, frame.emittedAtMs)
        assertEquals(10L, frame.sourceAgeAtEmitMs)
        assertEquals(12.5f, frame.xMm, 0.001f)
        assertEquals(-4f, frame.yMm, 0.001f)
        assertEquals(90.25f, frame.headingDeg, 0.001f)
        assertTrue(frame.valid)
        assertTrue(frame.imuUsed)
        // ODOM on RESPONSE is binary; it can never satisfy a W1 STOP/DRIVE waiter.
        assertNull(EspBleProtocol.commandReply(packet()))
    }

    @Test fun rejectsMalformedAndStaleFrames() {
        assertNull(EspBleOdomNotify.decode(packet().copyOf(8)))
        assertNull(EspBleOdomNotify.decode(packet().apply { this[1] = 2 }))
        assertNull(EspBleOdomNotify.decode(packet(emitted = 6500)))
        assertFalse(requireNotNull(EspBleOdomNotify.decode(packet(valid = false))).valid)
        assertEquals(2L, EspBleOdomNotify.forwardSequence(0xffffffffL, 1))
        assertNull(EspBleOdomNotify.forwardSequence(100, 100))
        assertNull(EspBleOdomNotify.forwardSequence(100, 99))
    }
}
