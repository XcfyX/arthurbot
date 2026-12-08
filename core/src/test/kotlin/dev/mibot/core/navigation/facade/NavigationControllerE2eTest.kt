package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.FrontierResult
import dev.mibot.core.navigation.planning.PlanErrorCode
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlanResult
import dev.mibot.core.navigation.planning.WorldPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * End-to-end fake-telemetry rehearsals: a frame stream builds the map, the
 * planner turns it into a path, and the snapshot carries the whole result.
 * Everything here is SOFTWARE — no device, no motion.
 */
class NavigationControllerE2eTest {

    @Test
    fun frameStreamBuildsMapThenPlansPath() {
        val controller = NavigationController(navConfig(initialPose = Pose2D(-2.0, -1.0, 0.0)))
        // Nine 0.2 m steps put the robot 3.2 m from the east wall, inside the
        // 3.5 m lidar range, so the whole room including the goal becomes observed.
        val lastT = mapRoom(controller, steps = 9)

        val goal = WorldPoint(1.5, -1.0)
        val plan = controller.planTo(goal, lastT)
        assertTrue("plan must succeed in the observed room, got $plan", plan is PlanResult.Success)
        val success = plan as PlanResult.Success
        assertTrue(success.waypoints.isNotEmpty())
        val last = success.waypoints.last()
        val distanceToGoal = hypot(last.xM - goal.xM, last.yM - goal.yM)
        assertTrue("path must end on the goal cell, distance=$distanceToGoal",
            distanceToGoal <= NAV_TEST_RESOLUTION * 0.8)

        val snapshot = controller.snapshot()
        assertEquals(NavigationStatus.NAVIGATING, snapshot.status)
        assertEquals(success.waypoints, snapshot.currentPath)
        assertEquals(goal, snapshot.currentGoal)
        assertNull(snapshot.lastPlanFailure)
        assertTrue(snapshot.grid.observedFraction > 0.05)
        assertTrue(snapshot.frames.sweepsAccepted >= 5)
        assertTrue(snapshot.homeRecorded)
        for (waypoint in success.waypoints) {
            assertFalse(
                "path must not cross an occupied cell: $waypoint",
                snapshot.grid.stateAt(waypoint.cellX, waypoint.cellY) == GridCellState.OCCUPIED,
            )
        }
    }

    @Test
    fun snapshotIsAnImmutableCopy() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val revision = controller.snapshot().revision
        val cells = controller.snapshot().grid.copyCells()
        val originalFirst = cells[0]
        cells[0] = 42.toByte()
        val fresh = controller.snapshot()
        assertEquals(originalFirst, fresh.grid.copyCells()[0])
        assertEquals("a snapshot keeps the revision it was taken at", revision, fresh.revision)
    }

    @Test
    fun telemetrySummaryNeverMapsCells() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val before = controller.snapshot().grid.observedFraction
        val result = controller.onTelemetryLidar(
            "{\"lidar\":{\"sweepAt\":1000,\"fresh\":true,\"enabled\":true," +
                "\"health\":\"OK\",\"coveragePct\":100,\"ageMs\":0}}",
            1_000L,
        )
        assertFalse(result.accepted)
        assertEquals(
            dev.mibot.core.navigation.mapping.SweepDropReason.SUMMARY_ONLY, result.dropReason)
        assertEquals(before, controller.snapshot().grid.observedFraction, 1e-12)
        assertEquals(NavigationStatus.MAPPING, controller.snapshot().status)
    }

    @Test
    fun firstAcceptedPoseRecordsHomeAndClearHomeRemovesIt() {
        val controller = NavigationController(navConfig(initialPose = Pose2D(1.0, 2.0, 0.0)))
        assertNull(controller.pose())
        assertFalse(controller.snapshot().homeRecorded)

        val update = controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        assertTrue(update.accepted)
        assertEquals(Pose2D(1.0, 2.0, 0.0), controller.pose())
        assertTrue(controller.snapshot().homeRecorded)
        // The departure cell is written as a standing cell, so a return-home plan
        // has a FREE goal instead of GOAL_UNKNOWN on its own start position.
        val grid = controller.snapshot().grid
        val homeX = kotlin.math.floor((1.0 - grid.originXM) / grid.resolutionM).toInt()
        val homeY = kotlin.math.floor((2.0 - grid.originYM) / grid.resolutionM).toInt()
        assertEquals(GridCellState.FREE, grid.stateAt(homeX, homeY))

        controller.clearHome()
        assertFalse(controller.snapshot().homeRecorded)
        val result = controller.planReturnHome(1_100L)
        assertTrue(result is PlanResult.Failure)
        assertEquals(PlanErrorCode.NO_HOME, (result as PlanResult.Failure).code)
        assertEquals(PlanErrorCode.NO_HOME, controller.snapshot().lastPlanFailure?.code)
    }

    @Test
    fun exploreNextChoosesAReachableFreeFrontierAndPlansToIt() {
        val controller = NavigationController(
            navConfig(planOptions = PlanOptions(robotRadiusM = 0.0),
                initialPose = Pose2D(-2.0, -1.0, 0.0)))
        val lastT = mapRoom(controller)
        val result = controller.exploreNext(lastT)
        assertTrue("expected a frontier target, got $result", result is FrontierResult.Target)
        val target = (result as FrontierResult.Target).selected
        val snapshot = controller.snapshot()
        assertEquals(
            GridCellState.FREE,
            snapshot.grid.stateAt(target.targetCell.x, target.targetCell.y),
        )
        assertEquals(result.reason, snapshot.frontierReason)
        assertEquals(target, snapshot.frontierTarget)
        assertNotNull("exploreNext must also plan the route by default", snapshot.currentPath)
        assertEquals(NavigationStatus.NAVIGATING, snapshot.status)
    }

    /** Drives a synthetic 0.2 m/step room stream: odometry baseline, then sweeps. */
    private fun mapRoom(controller: NavigationController, steps: Int = 6): Long {
        var t = 1_000L
        var counts = 0
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), t, 0.0)
        val baseline = controller.onLidarApi(
            sweepToApiJson(roomSweep(controller.pose()!!, t)), t)
        assertTrue(baseline.accepted)
        repeat(steps) {
            t += 100
            counts += 3942 // ≈ 0.2 m at countsPerMeter = 19710.4
            controller.onEncoderCounts(intArrayOf(counts, counts, counts, counts), t, 0.0)
            val result = controller.onLidarApi(
                sweepToApiJson(roomSweep(controller.pose()!!, t)), t)
            assertTrue("synthetic sweep rejected: $result", result.accepted)
        }
        return t
    }
}
