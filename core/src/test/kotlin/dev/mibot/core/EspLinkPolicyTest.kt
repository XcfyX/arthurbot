package dev.mibot.core

import dev.mibot.core.body.EspLinkPolicy
import org.junit.Assert.*
import org.junit.Test

class EspLinkPolicyTest {
    @Test fun handshakeCannotHangAndTelemetryMustActuallyArrive() {
        assertNull(EspLinkPolicy.lost(false, 100, 0, 0, 10_100))
        assertEquals("HANDSHAKE_TIMEOUT", EspLinkPolicy.lost(false, 100, 0, 0, 10_101))
        assertEquals("TELEMETRY_STALE", EspLinkPolicy.lost(true, 100, 0, 0, 12_200))
    }
    @Test fun aQuietRadioIsHeldWhileTheSocketStaysOpen() {
        // Two seconds is the stale-data line and the motion gate, not a teardown.
        assertFalse(EspLinkPolicy.holding(true, 200, 0, 2_200))
        assertTrue(EspLinkPolicy.holding(true, 200, 0, 2_201))
        assertNull(EspLinkPolicy.lost(true, 100, 200, 0, 12_200))
        assertEquals("TELEMETRY_STALE", EspLinkPolicy.lost(true, 100, 200, 0, 12_201))
    }
    @Test fun aQuietControlSocketIsLostOnlyAfterTheFullHold() {
        assertNull(EspLinkPolicy.lost(true, 100, 5_000, 3_000, 5_000))
        assertNull(EspLinkPolicy.lost(true, 100, 20_000, 9_000, 20_000))
        assertEquals("CONTROL_ACK_STALE", EspLinkPolicy.lost(true, 100, 20_000, 7_999, 20_000))
        // Never acknowledged at all is the session handshake, not a control timeout.
        assertNull(EspLinkPolicy.lost(true, 100, 20_000, 0, 20_000))
    }
    @Test fun staleAndFutureSamplesFailClosedWithBoundaryPreserved() {
        assertEquals("TELEMETRY_STALE", EspLinkPolicy.lost(true, 100, 201, 0, 200))
        assertEquals("CLOCK_INVALID", EspLinkPolicy.lost(false, 201, 0, 0, 200))
    }
    @Test fun reconnectBootAndStopInvalidateLateAckEvenWithReusedSequence() {
        assertTrue(EspLinkPolicy.matchesAck(7, 3, 1, 7, 3, 1))
        for (ack in listOf(Triple(6L, 3L, 1L), Triple(7L, 2L, 1L), Triple(7L, 3L, 2L)))
            assertFalse(EspLinkPolicy.matchesAck(7, 3, 1, ack.first, ack.second, ack.third))
        assertFalse(EspLinkPolicy.matchesAck(0, 3, 0, 0, 3, 0))
    }
    @Test fun replayedSnapshotCannotKeepTelemetryFresh() {
        val first = EspLinkPolicy.receivedAt(0, 0, 900, 100)
        val duplicate = EspLinkPolicy.receivedAt(900, first, 900, 2_500)
        assertEquals(100L, duplicate)
        assertEquals("TELEMETRY_STALE", EspLinkPolicy.lost(true, 50, duplicate, 0, 12_500))
        assertTrue(EspLinkPolicy.holding(true, duplicate, 0, 2_500))
        assertEquals(2_500L, EspLinkPolicy.receivedAt(900, first, 901, 2_500))
    }
    @Test fun aWifiScanPauseInsideTheHoldWindowKeepsProbingWithoutTearingDown() {
        // The single-radio phone stops traffic for seconds every minute while its radio
        // scans. Both channels are quiet beyond the diagnostic lines, yet far inside the
        // 12 s hold budgets: the socket must keep probing, never reconnect on this.
        assertNull(EspLinkPolicy.lost(true, 100, 52_000, 57_000, 60_000))
        assertTrue(EspLinkPolicy.holding(true, 52_000, 57_000, 60_000))
    }
    @Test fun holdingIsNotReportedOnAClosedLink() {
        assertFalse(EspLinkPolicy.holding(false, 57_000, 57_000, 60_000))
    }
}
