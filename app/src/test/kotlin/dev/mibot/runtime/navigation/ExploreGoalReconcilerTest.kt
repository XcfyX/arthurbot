package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-C2 reconciliation classifier: the six fixed branches and their precedence.
 * No device, no transport, no timers.
 */
class ExploreGoalReconcilerTest {

    private val sentGoal = 42

    @Test fun `branch 1 - a changed bootId fails as ESP_REBOOTED before anything else`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(
                bootId = 200L, stopCounter = 5L, activeGoalId = sentGoal.toLong()),
            poseStill = true, goalFound = null,
        )
        val failed = verdict as ReconcileVerdict.Failed
        assertEquals("ESP_REBOOTED", failed.code)
    }

    @Test fun `branch 2 - a stopCounter jump is STOPPED by ESP`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 6L, activeGoalId = sentGoal.toLong()),
            poseStill = true, goalFound = null,
        )
        assertEquals(ReconcileVerdict.StoppedByEsp("stopCounter 5 → 6"), verdict)
    }

    @Test fun `branch 2 - a latched e-stop is STOPPED by ESP`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 5L, estopLatched = true,
                lastStopPath = "LATCH_STOP"),
            poseStill = true, goalFound = null,
        )
        assertTrue(verdict is ReconcileVerdict.StoppedByEsp)
    }

    @Test fun `branch 3 - the same activeGoalId returns to normal monitoring`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 5L,
                activeGoalId = sentGoal.toLong(), lastFinishedGoalId = 0L),
            poseStill = true, goalFound = null,
        )
        assertEquals(ReconcileVerdict.Active, verdict)
    }

    @Test fun `branch 4 - lastFinishedGoalId consumes the ESP's own result`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 5L,
                activeGoalId = 0L, lastFinishedGoalId = sentGoal.toLong(),
                lastGoalSuccess = true, lastGoalReason = "REACHED"),
            poseStill = true, goalFound = null,
        )
        assertEquals(ReconcileVerdict.Finished(true, "REACHED"), verdict)
    }

    @Test fun `branch 5 - not enqueued while standing still allows the single retry`() {
        val verdict = ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 5L,
                activeGoalId = 0L, lastFinishedGoalId = 0L),
            poseStill = true, goalFound = false,
        )
        assertEquals(ReconcileVerdict.NotEnqueued, verdict)
        // Moving chassis: the same evidence must not authorize a retry.
        assertNull(ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 5L,
                activeGoalId = 0L, lastFinishedGoalId = 0L),
            poseStill = false, goalFound = false,
        ))
    }

    @Test fun `branch 6 - exhausted polls and an unconfirmed retry are named failures`() {
        val lost = ExploreGoalReconciler.exhausted("no STATUS")
        assertEquals("TRANSPORT_LOST", (lost as ReconcileVerdict.Failed).code)
        val unconfirmed = ExploreGoalReconciler.unconfirmed("still unknown after retry")
        assertEquals("TRANSPORT_UNCONFIRMED", (unconfirmed as ReconcileVerdict.Failed).code)
    }

    @Test fun `missing firmware fields are unknown, never a fabricated stop or reboot`() {
        assertNull(ExploreGoalReconciler.classify(
            sentBootId = 100L, sentStopCounter = 5L, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(),
            poseStill = true, goalFound = null,
        ))
    }

    @Test fun `an unknown sent baseline cannot invent a stopCounter change`() {
        assertNull(ExploreGoalReconciler.classify(
            sentBootId = null, sentStopCounter = null, sentGoalId = sentGoal,
            evidence = ExploreGoalEvidence(bootId = 100L, stopCounter = 0L, activeGoalId = 7L),
            poseStill = true, goalFound = null,
        ))
    }

    @Test fun `the polling contract is 300 ms times 5 and one retry`() {
        assertEquals(300L, ExploreGoalReconciler.POLL_INTERVAL_MS)
        assertEquals(5, ExploreGoalReconciler.MAX_POLLS)
        assertEquals(1, ExploreGoalReconciler.MAX_RETRIES)
        assertTrue(ExploreGoalReconciler.MAX_POLLS * ExploreGoalReconciler.POLL_INTERVAL_MS <= 3_000L)
    }
}
