package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.LocalCameraMount
import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.MetricDistance
import dev.mibot.runtime.perception.CameraObstacleHit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionAutonomySafetyTest {
    private fun hit(
        rangeM: Double,
        bearingRad: Double = 0.0,
        radiusM: Double = .12,
        uncertaintyM: Double = .02,
    ) = CameraObstacleHit(
        MetricDistance(rangeM, uncertaintyM, DistanceSource.MONOCULAR_FLOOR_OCCLUSION, 1000, .6),
        bearingRad, radiusM, dynamic = false)

    private val move = EspFiniteGoal.Step.Move(100, 90)
    private val mount = LocalCameraMount(.0, .0)

    @Test fun obstacleFrameInsideTheOld1801To2700GapStillBlocks() {
        // cameraFailure accepts a navigation frame up to 2700 ms, but imminentObstacle used to
        // return false from 1801 ms on. At 2200 ms the navigator called the camera good and then
        // submitted a real motion goal with no obstacle check at all.
        for (age in listOf(1801L, 2200L, 2_699L, VisionObstacleGuard.NAV_FRAME_MAX_AGE_MS)) {
            assertTrue("age=$age must be checked, not fail-open",
                VisionObstacleGuard.imminent(move, listOf(hit(.45)), mount, .16, age))
        }
        // At the exact camera deadline an obstacle-free frame is still usable.
        assertFalse(VisionObstacleGuard.imminent(move, emptyList(), mount, .16,
            VisionObstacleGuard.NAV_FRAME_MAX_AGE_MS))
        // One millisecond later the frame cannot authorize motion, even with no obstacle listed.
        assertTrue(VisionObstacleGuard.imminent(move, emptyList(), mount, .16,
            VisionObstacleGuard.NAV_FRAME_MAX_AGE_MS + 1))
        // A missing frame is equally fail-closed.
        assertTrue(VisionObstacleGuard.imminent(move, emptyList(), mount, .16, null))
    }

    @Test fun forwardCheckCountsBodyAndObstacleRadius() {
        // Old rule: range.minMeters(.48) < .32 was false and bearing(.5 rad) < .47 was false, so
        // this obstacle was ignored even though a 0.20 m body radius plus a 0.20 m obstacle sits
        // across the forward corridor.
        assertTrue(VisionObstacleGuard.forwardThreat(
            hit(.50, bearingRad = .5, radiusM = .20), mount, footprintRadiusM = .20))
        // Body radius alone: a 0.30 m swept body has only .23 m surface gap at .55 m centre range.
        assertTrue(VisionObstacleGuard.forwardThreat(
            hit(.55, radiusM = .12), mount, footprintRadiusM = .30))
        // The same geometry farther away is not an imminent obstacle.
        assertFalse(VisionObstacleGuard.forwardThreat(
            hit(1.50, radiusM = .20), mount, footprintRadiusM = .20))
        // A point behind the robot cannot be hit by moving forward.
        assertFalse(VisionObstacleGuard.forwardThreat(
            hit(.30, bearingRad = Math.PI), mount, footprintRadiusM = .20))
    }

    @Test fun turnSweepStillUsesTheExistingFootprintCheck() {
        // Regression guard: the forward rewrite must not weaken the in-place rotation sweep.
        val touching = hit(.10, radiusM = .12)
        assertTrue(VisionObstacleGuard.imminent(EspFiniteGoal.Step.Turn(90),
            listOf(touching), mount, .161421356, 1000))
        assertFalse(VisionObstacleGuard.imminent(EspFiniteGoal.Step.Turn(90),
            listOf(hit(.70, radiusM = .12)), mount, .161421356, 1000))
    }

    @Test fun cancellationWhileSubmissionIsSuspendedStillIssuesGlobalStop() = runBlocking {
        var stops = 0
        val fence = VisionGoalStopFence { stops++ }
        val suspending = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            // `attempt` arms the fence before this suspension, exactly as sendGoalOnce persists
            // the task id before it awaits the ESP response.
            fence.attempt {
                entered.complete(Unit)
                suspending.await()
                Unit
            }
        }
        entered.await()
        job.cancel()
        job.join()
        assertEquals("a goal may already be on the ESP", 1, stops)
        // The navigator finally settles again; the fence is idempotent.
        fence.settle()
        assertEquals(1, stops)
    }

    @Test fun acceptedSubmissionWithoutConfirmationIsStoppedAtSettle() = runBlocking {
        var stops = 0
        val fence = VisionGoalStopFence { stops++ }
        fence.attempt { Unit }
        // sendGoalOnce returned, but no FINISHED/rejection query has cleared it yet.
        fence.settle()
        assertEquals(1, stops)
    }

    @Test fun rejectionProvenNotToStartAGoalDoesNotStopTwice() = runBlocking {
        var stops = 0
        val fence = VisionGoalStopFence { stops++ }
        assertEquals("REJECTED", fence.attempt { "REJECTED" })
        // The caller already issued its explicit STOP in the rejection branch.
        fence.confirmNoGoal()
        fence.settle()
        assertEquals(0, stops)
    }

    @Test fun exceptionDuringSubmissionAlsoStops() {
        var stops = 0
        val fence = VisionGoalStopFence { stops++ }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { fence.attempt<Unit> { error("transport died") } }
        }
        assertEquals(1, stops)
    }
}
