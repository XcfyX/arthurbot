package dev.mibot.runtime.perception

import dev.mibot.core.state.Pose
import dev.mibot.core.vision.GroundOcclusionHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2-09: two-frame occlusion confirmation must be invalidated by time and by pose. Without the
 * bound, a real obstacle at a new bearing after the robot turned was dropped, and a stale hit
 * could keep confirming a ghost. Out-of-frame evidence must not become a blocker.
 */
class OcclusionConfirmationTest {
    private fun hit(bearing: Double = .2, range: Double = .5, at: Long) =
        GroundOcclusionHit(bearing, range, .6, at)

    private fun pose(x: Double = 0.0, y: Double = 0.0, heading: Double = 0.0, valid: Boolean = true) =
        Pose(x, y, heading, simulated = false, valid = valid)

    @Test fun sameViewpointWithinTheWindowConfirmsAndSmoothsRange() {
        val tracker = OcclusionConfirmation()
        assertTrue(tracker.confirm(listOf(hit(range = .5, at = 1_000)), true, 1_000, pose()).isEmpty())
        val confirmed = tracker.confirm(listOf(hit(range = .6, at = 1_500)), true, 1_500, pose())
        assertEquals(1, confirmed.size)
        assertEquals(.56, confirmed.single().rangeM, .000001)
    }

    @Test fun translationResetsTheAnchorSoARealObstacleIsNotFiltered() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(at = 1_000)), true, 1_000, pose(x = 0.0))
        // The robot moved 0.15 m: the old bearing describes a different viewpoint, so no match.
        assertTrue(tracker.confirm(listOf(hit(at = 1_600)), true, 1_600, pose(x = .15)).isEmpty())
        // The next frame uses the new viewpoint as its anchor and confirms normally.
        assertEquals(1, tracker.confirm(listOf(hit(at = 2_100)), true, 2_100, pose(x = .15)).size)
    }

    @Test fun headingChangeResetsTheAnchorAndOldBearingCannotConfirmAGhost() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(bearing = -.3, at = 1_000)), true, 1_000, pose(heading = 0.0))
        assertTrue(tracker.confirm(listOf(hit(bearing = -.3, at = 1_600)), true, 1_600,
            pose(heading = .2)).isEmpty())
        // A new anchor at the new heading confirms the obstacle that is really visible now.
        assertEquals(1, tracker.confirm(listOf(hit(bearing = -.3, at = 2_100)), true, 2_100,
            pose(heading = .2)).size)
    }

    @Test fun clockGapDropsStaleEvidence() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(at = 1_000)), true, 1_000, pose())
        assertTrue(tracker.confirm(listOf(hit(at = 4_000)), true, 4_000, pose()).isEmpty())
        // The 4 s frame becomes the new anchor; the next close frame confirms.
        assertEquals(1, tracker.confirm(listOf(hit(at = 4_500)), true, 4_500, pose()).size)
    }

    @Test fun invalidScanDoesNotReplaceTheLastValidAnchor() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(at = 1_000)), true, 1_000, pose())
        assertTrue(tracker.confirm(listOf(hit(at = 1_500)), false, 1_500, pose()).isEmpty())
        // Compared with the last valid frame, not the rejected one.
        assertEquals(1, tracker.confirm(listOf(hit(at = 2_000)), true, 2_000, pose()).size)
    }

    @Test fun unknownPoseFallsBackToTheTimeBound() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(at = 1_000)), true, 1_000, pose(valid = false))
        assertEquals(1, tracker.confirm(listOf(hit(at = 1_500)), true, 1_500,
            pose(valid = false)).size)
    }

    @Test fun resetForgetsTheAnchor() {
        val tracker = OcclusionConfirmation()
        tracker.confirm(listOf(hit(at = 1_000)), true, 1_000, pose())
        tracker.reset()
        assertTrue(tracker.confirm(listOf(hit(at = 1_500)), true, 1_500, pose()).isEmpty())
    }
}
