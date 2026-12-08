package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.WorldPoint
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP-B2 straight-line segment recheck used by the exploration coordinator. */
class NavigationSegmentTest {

    @Test fun `a straight line through observed free cells is clear`() {
        val controller = NavigationController(
            navConfig(planOptions = PlanOptions(robotRadiusM = 0.0, unknownTraversable = true)),
        )
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L, 0.0)
        val pose = controller.pose()!!
        val ingest = controller.onLidarApi(sweepToApiJson(roomSweep(pose, 1_000L)), 1_000L)
        assertTrue("synthetic room sweep must be accepted, got $ingest", ingest.accepted)

        assertTrue(
            "the segment from the robot to the interior of the room must be clear",
            controller.isStraightLineClear(pose, WorldPoint(1.0, 0.0)),
        )
    }

    @Test fun `a straight line that ends inside the observed wall is not clear`() {
        val controller = NavigationController(
            navConfig(planOptions = PlanOptions(robotRadiusM = 0.0, unknownTraversable = true)),
        )
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L, 0.0)
        val pose = controller.pose()!!
        assertTrue(controller.onLidarApi(sweepToApiJson(roomSweep(pose, 1_000L)), 1_000L).accepted)

        assertFalse(
            "the east wall at 3.0 m must block the segment",
            controller.isStraightLineClear(pose, WorldPoint(3.1, 0.0)),
        )
    }
}
