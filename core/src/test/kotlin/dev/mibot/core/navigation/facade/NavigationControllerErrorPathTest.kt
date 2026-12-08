package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.SweepDropReason
import dev.mibot.core.navigation.planning.ObstacleRecoveryMachine
import dev.mibot.core.navigation.planning.PlanErrorCode
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlanResult
import dev.mibot.core.navigation.planning.RecoveryAction
import dev.mibot.core.navigation.planning.RecoveryConfig
import dev.mibot.core.navigation.planning.RecoveryState
import dev.mibot.core.navigation.planning.WorldPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Error and edge paths of the facade: throttling, bad frames, time regressions, missing maps. */
class NavigationControllerErrorPathTest {

    @Test
    fun malformedLidarJsonIsDroppedWithACode() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val result = controller.onLidarApi("{not json", 1_000L)
        assertFalse(result.accepted)
        assertEquals(FrameRejectReason.MALFORMED_INPUT, result.rejectReason)
        assertEquals(SweepDropReason.MALFORMED_INPUT, result.dropReason)
        assertEquals(1L, controller.snapshot().frames.framesMalformed)
        assertEquals(0L, controller.snapshot().frames.sweepsAccepted)
    }

    @Test
    fun throttlingDropsOnlyTheFastFrames() {
        val controller = NavigationController(navConfig(minFrameIntervalMs = 200L))
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L, 0.0)
        val pose = controller.pose()!!
        val first = controller.onLidarApi(sweepToApiJson(roomSweep(pose, 1_000L)), 1_000L)
        assertTrue(first.accepted)

        val tooSoon = controller.onLidarApi(sweepToApiJson(roomSweep(pose, 1_100L)), 1_100L)
        assertFalse(tooSoon.accepted)
        assertEquals(FrameRejectReason.THROTTLED, tooSoon.rejectReason)
        assertEquals(1L, controller.snapshot().frames.framesThrottled)
        assertEquals(1L, controller.snapshot().frames.sweepsAccepted)

        // Keep the pose fresh at 1_300 ms so the only remaining reason to drop
        // this frame is throttling. Two zero-count samples stay inside the
        // 250 ms gap bound and invent no motion.
        assertTrue(controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_250L, 0.0).accepted)
        assertTrue(controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_300L, 0.0).accepted)
        val later = controller.onLidarApi(sweepToApiJson(roomSweep(pose, 1_300L)), 1_300L)
        assertTrue(later.accepted)
        assertEquals(1L, controller.snapshot().frames.framesThrottled)
    }

    @Test
    fun telemetrySummaryIsNeverThrottled() {
        val controller = NavigationController(navConfig(minFrameIntervalMs = 10_000L))
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L, 0.0)
        val sweep = roomSweep(controller.pose()!!, 1_000L)
        controller.onLidarApi(sweepToApiJson(sweep), 1_000L)
        val summary = controller.onTelemetryLidar(
            "{\"lidar\":{\"sweepAt\":1010,\"fresh\":true,\"enabled\":true," +
                "\"health\":\"OK\",\"coveragePct\":100,\"ageMs\":0}}",
            1_010L,
        )
        // Summary frames are bookkeeping only: not map evidence, but never throttled.
        assertFalse(summary.accepted)
        assertEquals(SweepDropReason.SUMMARY_ONLY, summary.dropReason)
        assertNull(summary.rejectReason)
        assertEquals(0L, controller.snapshot().frames.framesThrottled)
    }

    @Test
    fun timestampRegressionIsRefusedAndDoesNotMoveThePose() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val count = controller.onEncoderCounts(intArrayOf(3942, 3942, 3942, 3942), 1_100L)
        assertTrue(count.accepted)
        val movedPose = controller.pose()!!
        assertTrue("pose must advance: $movedPose", movedPose.xM > 0.19)

        val regressed = controller.onEncoderCounts(
            intArrayOf(100000, 100000, 100000, 100000), 1_050L)
        assertFalse(regressed.accepted)
        assertEquals(
            dev.mibot.core.navigation.mapping.OdometryRejectReason.TIMESTAMP_NOT_MONOTONIC,
            regressed.rejectReason,
        )
        assertEquals(movedPose, controller.pose())
        assertEquals(1L, controller.snapshot().frames.odometryRejected)
    }

    @Test
    fun aGapLongerThan250msIsRefusedWithoutInventingMotion() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val before = controller.pose()!!
        val gapped = controller.onEncoderCounts(intArrayOf(1_000_000, 1_000_000, 1_000_000, 1_000_000), 1_400L)
        assertFalse(gapped.accepted)
        assertEquals(
            dev.mibot.core.navigation.mapping.OdometryRejectReason.SAMPLE_GAP,
            gapped.rejectReason,
        )
        assertEquals(before, controller.pose())
    }

    @Test
    fun planningWithoutAPoseFailsWithACodeNotAnEmptyPath() {
        val controller = NavigationController(navConfig())
        val result = controller.planTo(WorldPoint(0.0, 0.0), 1_000L)
        assertTrue(result is PlanResult.Failure)
        val failure = result as PlanResult.Failure
        assertEquals(PlanErrorCode.INVALID_REQUEST, failure.code)
        val snapshot = controller.snapshot()
        assertNull(snapshot.currentPath)
        assertEquals(PlanErrorCode.INVALID_REQUEST, snapshot.lastPlanFailure?.code)
        assertEquals(1_000L, snapshot.lastPlanFailure?.atMs)
        assertEquals(NavigationStatus.IDLE, snapshot.status)
    }

    @Test
    fun planningFailureKeepsAConcreteCodeAndClearsTheOldPath() {
        val controller = NavigationController(navConfig(planOptions = PlanOptions(robotRadiusM = 0.0)))
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        val sweep = roomSweep(controller.pose()!!, 1_000L)
        assertTrue(controller.onLidarApi(sweepToApiJson(sweep), 1_000L).accepted)

        val reachable = controller.planTo(WorldPoint(1.0, 0.0), 1_000L)
        assertTrue(reachable is PlanResult.Success)
        assertNotNull(controller.snapshot().currentPath)

        // (10, 10) m is far outside the 80×60 @0.1 m test grid.
        val outside = controller.planTo(WorldPoint(10.0, 10.0), 1_100L)
        assertTrue(outside is PlanResult.Failure)
        assertEquals(PlanErrorCode.OUT_OF_BOUNDS, (outside as PlanResult.Failure).code)
        val snapshot = controller.snapshot()
        assertNull("a failed plan must not leave the previous path in place", snapshot.currentPath)
        assertEquals(PlanErrorCode.OUT_OF_BOUNDS, snapshot.lastPlanFailure?.code)
    }

    @Test
    fun goalOnAnOccupiedCellIsRefusedNotSnapped() {
        val controller = NavigationController(navConfig(planOptions = PlanOptions(robotRadiusM = 0.0)))
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        controller.onLidarApi(sweepToApiJson(roomSweep(controller.pose()!!, 1_000L)), 1_000L)

        // Find a real occupied cell from the observed room wall and aim at it.
        val snapshot = controller.snapshot()
        var occupied: Pair<Int, Int>? = null
        outer@ for (y in 0 until snapshot.grid.height) {
            for (x in 0 until snapshot.grid.width) {
                if (snapshot.grid.stateAt(x, y) ==
                    dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED
                ) {
                    occupied = x to y
                    break@outer
                }
            }
        }
        assertNotNull("the synthetic room must produce occupied cells", occupied)
        val (cx, cy) = occupied!!
        val world = WorldPoint(
            NAV_TEST_ORIGIN_X + (cx + 0.5) * NAV_TEST_RESOLUTION,
            NAV_TEST_ORIGIN_Y + (cy + 0.5) * NAV_TEST_RESOLUTION,
        )
        val result = controller.planTo(world, 1_100L)
        assertTrue(result is PlanResult.Failure)
        assertEquals(PlanErrorCode.GOAL_IN_OBSTACLE, (result as PlanResult.Failure).code)
    }

    @Test
    fun stuckEpisodeDropsTheRouteAndNeedsAnExplicitReset() {
        val controller = NavigationController(
            navConfig(
                planOptions = PlanOptions(robotRadiusM = 0.0),
                recoveryConfig = RecoveryConfig(
                    blockedTimeoutMs = 100L,
                    replanCooldownMs = 50L,
                    maxReplans = 0,
                ),
            )
        )
        // A corridor one cell wide with the robot facing north: the first sweep
        // reports a wall 0.35 m ahead in the heading window once the route is up.
        controller.loadMap(
            writeMapFile(
                java.io.File.createTempFile("nav-corridor", ".map").also { it.deleteOnExit() },
                corridorGrid(),
                corridorStartPose(),
            )
        )
        val plan = controller.planTo(corridorGoal(), 1_000L)
        assertTrue("corridor route must plan: $plan", plan is PlanResult.Success)

        val blocked = sweepWithBins(listOf(0 to 0.2, 1 to 0.25, 89 to 0.3), 1_000L)
        controller.onSweep(blocked, 1_000L)
        controller.tick(1_050L) // enters BLOCKED
        assertEquals(NavigationStatus.BLOCKED, controller.snapshot().status)
        controller.tick(1_400L) // timeout with maxReplans=0 => STUCK
        val snapshot = controller.snapshot()
        assertEquals(NavigationStatus.STUCK, snapshot.status)
        assertEquals(RecoveryState.STUCK, snapshot.recovery.state)
        assertEquals(RecoveryAction.REPORT_STUCK, snapshot.recovery.action)
        assertNull("STUCK must not leave a followable route", snapshot.currentPath)
        assertNull(snapshot.currentGoal)
        controller.resetRecovery()
        assertEquals(NavigationStatus.MAPPING, controller.snapshot().status)
    }

    @Test
    fun blockageStatusIsReportedButIdleNeverEngagesRecovery() {
        val controller = NavigationController(navConfig())
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L)
        controller.onSweep(sweepWithBins(listOf(0 to 0.2), 1_000L), 1_000L)
        val snapshot = controller.tick(1_500L)
        assertNotNull(snapshot.blockage)
        assertEquals(RecoveryState.CLEAR, snapshot.recovery.state)
        assertEquals(NavigationStatus.MAPPING, snapshot.status)
    }

    @Test
    fun exploringWithoutAPoseReportsInvalidPose() {
        val controller = NavigationController(navConfig())
        val result = controller.exploreNext(1_000L)
        assertEquals(
            dev.mibot.core.navigation.planning.FrontierReason.INVALID_POSE, result.reason)
        assertEquals(
            dev.mibot.core.navigation.planning.FrontierReason.INVALID_POSE,
            controller.snapshot().frontierReason)
        assertNull(controller.snapshot().frontierTarget)
    }
}
