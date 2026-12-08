package dev.mibot.runtime.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5e-05 (client side): a DRIVER snapshot that says STOP/ESTOP must end the local 200 ms HOLD
 * renewal, otherwise the next renewal can revive motion after another console's stop.
 */
class RemoteDriverSignalTest {
    @Test fun stopReasonsEndThePressEvenWhileTheSeatIsStillGranted() {
        for (reason in RemoteDriverSignal.STOP_REASONS) {
            assertTrue(
                "reason $reason must end the local press",
                RemoteDriverSignal.shouldEndPress(granted = true, reason = reason),
            )
        }
    }

    @Test fun anUnrelatedSnapshotKeepsThePressAlive() {
        assertFalse(RemoteDriverSignal.shouldEndPress(true, reason = "CLAIMED"))
        assertFalse(RemoteDriverSignal.shouldEndPress(true, reason = ""))
    }

    @Test fun losingTheSeatEndsThePress() {
        assertTrue(RemoteDriverSignal.shouldEndPress(false, reason = "BUSY"))
        assertTrue(RemoteDriverSignal.shouldEndPress(false, reason = "RELEASED"))
    }
}
