package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-16: the displayed SAS contains a space; users routinely type the six digits without it.
 * Also, the poll window is derived from the Host TTL instead of a hard-coded 83 s.
 */
class PairingConfirmationTest {
    @Test
    fun `only the code shown on the requesting device is accepted`() {
        assertTrue(PairingConfirmation.accepted("123 456", "123 456"))
        assertFalse(PairingConfirmation.accepted("123 456", "123 457"))
        assertFalse(PairingConfirmation.accepted(null, "123 456"))
        assertFalse(PairingConfirmation.accepted("123 456", null))
    }

    @Test
    fun `digits typed without the display separator are accepted`() {
        assertTrue(PairingConfirmation.accepted("123 456", "123456"))
        assertTrue(PairingConfirmation.accepted("123456", "123456"))
        assertFalse(PairingConfirmation.accepted("123 456", "12345"))
        assertFalse(PairingConfirmation.accepted("123 456", "1234567"))
    }

    @Test
    fun `poll window covers the host pairing ttl`() {
        assertEquals(200, PairingPollPolicy.maxAttempts(300_000L, 1_500L))
        // 83 s no longer wins: the old magic number must never replace the protocol TTL again.
        assertTrue(PairingPollPolicy.maxAttempts() > 55)
    }
}
