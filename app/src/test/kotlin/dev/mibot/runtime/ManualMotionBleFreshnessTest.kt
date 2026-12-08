package dev.mibot.runtime

import dev.mibot.core.link.SafetyStopProof
import dev.mibot.core.link.SessionStopEvidence
import dev.mibot.core.link.StopProof
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WO-Q1B: BLE STATUS READ reports about every 800 ms. The manual motion gate's old 500 ms window
 * left roughly 300 ms of every cycle outside it, so a press issued there produced
 * `PRESS_REFUSED ... ble=Unproven(reason=STALE_SNAPSHOT)` and the handshake collapsed into
 * `AUTO_STOP_REFUSED:OTHER_REFUSAL`. The window is now one full read cycle (1000 ms); it is widened
 * rather than removed, so a missed cycle still refuses.
 *
 * `evaluateManualMotionGate` is a private method on an `AndroidViewModel`, so this pins the same
 * composition it performs: the freshness helper it now calls, followed by `SafetyStopProof.prove`.
 */
class ManualMotionBleFreshnessTest {
    private fun bleFresh(
        ageMs: Long,
        fresh: Boolean = true,
        fault: Boolean? = false,
        connection: String = "CONNECTED",
        receivedAt: Long = 10_000L,
    ) = ManualMotionBleFreshness.isFresh(connection, fresh, fault, receivedAt, receivedAt + ageMs)

    private fun bleProofAt(ageMs: Long) = SafetyStopProof.prove(SessionStopEvidence(
        linkGeneration = 2,
        stopGeneration = 2,
        ackGeneration = 2,
        stopAck = "ACK_ACCEPTED",
        latched = false,
        stopCounter = 9,
        fresh = bleFresh(ageMs),
    ))

    @Test
    fun `a BLE snapshot stays fresh through a full 800 ms read cycle`() {
        assertTrue(bleFresh(0))
        assertTrue(bleFresh(500))
        assertTrue("the first try in the old dead gap", bleFresh(800))
        assertTrue(bleFresh(900))
        assertTrue(bleFresh(1_000))
    }

    @Test
    fun `a BLE snapshot older than 1000 ms is still stale`() {
        assertFalse(bleFresh(1_001))
        assertFalse(bleFresh(1_500))
        assertFalse(bleFresh(2_000))
        assertFalse("a timestamp in the future is clock skew, not freshness", bleFresh(-1))
    }

    @Test
    fun `the gate no longer produces STALE_SNAPSHOT inside one read cycle`() {
        assertEquals(StopProof.Proven, bleProofAt(800))
        assertEquals(StopProof.Proven, bleProofAt(1_000))
        assertEquals(StopProof.Unproven("STALE_SNAPSHOT"), bleProofAt(1_001))
    }

    @Test
    fun `widening the window keeps the other BLE preconditions`() {
        assertFalse(bleFresh(800, fresh = false))
        assertFalse(bleFresh(800, fault = true))
        assertFalse("absent telemetry is unknown, not healthy", bleFresh(800, fault = null))
        assertFalse(bleFresh(800, connection = "DISCONNECTED"))
        assertFalse(ManualMotionBleFreshness.isFresh("CONNECTED", true, false, 0L, 800L))
    }
}
