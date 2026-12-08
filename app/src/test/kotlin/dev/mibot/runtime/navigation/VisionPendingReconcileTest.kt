package dev.mibot.runtime.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2-04: a persisted finite-goal record is queried by task ID and never replayed. The old
 * reconcile kept the record forever when the ESP boot changed, so an ESP reboot left every
 * later navigation start reporting "state unknown" instead of clearing the stale fence.
 */
class VisionPendingReconcileTest {
    private fun clear(
        storedBoot: Long = 7,
        currentBoot: Long? = 7,
        found: Boolean? = null,
        state: String? = null,
        startedMs: Long = 1_000,
        nowMs: Long = 1_000,
    ) = VisionPendingReconcile.shouldClear(storedBoot, currentBoot, found, state, startedMs, nowMs)

    @Test fun espRebootClearsTheOldGoalInsteadOfBlockingForever() {
        // The stored record was submitted under boot 7; the ESP now reports boot 8. A reboot
        // drops all finite tasks, so the record is stale and safe to drop.
        assertTrue(clear(storedBoot = 7, currentBoot = 8))
        assertTrue(clear(storedBoot = 7, currentBoot = 9, found = true, state = "RUNNING"))
    }

    @Test fun offlineOrUnknownBootKeepsTheFence() {
        // Without a live boot number the chassis might still be executing the old goal.
        assertFalse(clear(currentBoot = null))
    }

    @Test fun sameBootRunningGoalIsStillUnresolved() {
        assertFalse(clear(found = true, state = "RUNNING"))
        assertFalse(clear(found = true, state = "QUEUED"))
        assertFalse(clear(found = true, state = "UNKNOWN"))
    }

    @Test fun sameBootFinishedGoalIsReconciled() {
        assertTrue(clear(found = true, state = "FINISHED"))
    }

    @Test fun sameBootMissingGoalKeepsTheInFlightSubmissionWindow() {
        // Not found is not final yet: the submission may still be in flight on this phone boot.
        assertFalse(clear(found = false, startedMs = 5_000, nowMs = 5_500))
    }

    @Test fun sameBootMissingGoalClearsAfterTheSubmissionWindow() {
        assertTrue(clear(found = false, startedMs = 5_000, nowMs = 7_000))
        assertTrue(clear(found = false, startedMs = 5_000, nowMs = 7_001))
    }

    @Test fun phoneRestartMakesTheOldMissingSubmissionFinalImmediately() {
        // SystemClock.elapsedRealtime restarted, so a stored startedMs above now belongs to the
        // previous phone boot. No submission can still be in flight; waiting would deadlock.
        assertTrue(clear(found = false, startedMs = 90_000, nowMs = 1_500))
    }

    @Test fun sameBootQueryFailureStaysUnknown() {
        assertFalse(clear(found = null))
    }
}
