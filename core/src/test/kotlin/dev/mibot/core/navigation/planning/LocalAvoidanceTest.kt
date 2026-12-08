package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAvoidanceTest {

    private val detector = LidarBlockageDetector()

    // ---- LidarBlockageDetector -------------------------------------------------

    @Test
    fun clearSweepReportsNoBlockage() {
        val report = detector.detect(sweep90All(2.0), headingRobotRad = 0.0, nowMs = 1_000L)
        assertEquals(BlockageStatus.OK, report.status)
        assertFalse(report.detected)
        assertTrue(report.blockedRuns.isEmpty())
        assertEquals(2.0, report.nearestRangeM, 1e-9)
        // Bins within ±30° of 0°: 2°+4°i ∈ [-30,30] -> i = 0..7 and 82..89 minus bin 7 (30°).
        assertEquals(15, report.consideredBins)
    }

    @Test
    fun closeEchoStraightAheadIsDetected() {
        val report = detector.detect(sweep90(0 to 0.2, 1 to 0.2), headingRobotRad = 0.0, nowMs = 1_000L)
        assertTrue(report.detected)
        assertEquals(1, report.blockedRuns.size)
        val run = report.blockedRuns.single()
        assertEquals(0, run.firstBin)
        assertEquals(1, run.lastBin)
        assertEquals(2, run.binCount)
        assertEquals(0.2, run.minRangeM, 1e-9)
        assertEquals(0.2, report.nearestRangeM, 1e-9)
    }

    @Test
    fun echoBeyondStopRangeIsNotABlock() {
        val report = detector.detect(sweep90All(0.6), headingRobotRad = 0.0, nowMs = 1_000L)
        assertFalse(report.detected)
        assertEquals(0.6, report.nearestRangeM, 1e-9)
    }

    @Test
    fun obstacleBehindAndToTheSideIsIgnored() {
        // Bin 45 is 182°, behind the robot; bin 60 is 242°.
        val report = detector.detect(sweep90(45 to 0.1, 60 to 0.1), headingRobotRad = 0.0, nowMs = 1_000L)
        assertFalse(report.detected)
    }

    @Test
    fun headingRotationMovesTheWindow() {
        // Bin 45 (~182°) becomes "straight ahead" when the robot faces 182°.
        val report = detector.detect(
            sweep90(45 to 0.15),
            headingRobotRad = Math.toRadians(182.0),
            nowMs = 1_000L,
        )
        assertTrue(report.detected)
        assertEquals(45, report.blockedRuns.single().firstBin)
    }

    @Test
    fun singleBinNeedsToBeVeryClose() {
        val limits = BlockageLimits()
        // 0.30 m is below stopRangeM but above stopRangeM * 0.5 = 0.175 m.
        val report = detector.detect(sweep90(3 to 0.30), headingRobotRad = 0.0, nowMs = 1_000L)
        assertFalse("one bin at 0.30 m is not enough", report.detected)

        val emergency = detector.detect(sweep90(3 to 0.10), headingRobotRad = 0.0, nowMs = 1_000L)
        assertTrue("one bin at 0.10 m must count", emergency.detected)
        assertEquals(1, emergency.blockedRuns.single().binCount)
    }

    @Test
    fun runWrapsAcrossBinZero() {
        val report = detector.detect(sweep90(89 to 0.2, 0 to 0.2, 1 to 0.2), headingRobotRad = 0.0,
            nowMs = 1_000L)
        assertTrue(report.detected)
        assertEquals(1, report.blockedRuns.size)
        val run = report.blockedRuns.single()
        assertEquals(89, run.firstBin)
        assertEquals(1, run.lastBin)
        assertEquals(3, run.binCount)
    }

    @Test
    fun missingEchoesNeverCountAsObstacles() {
        // Bins 0 and 1 are NaN inside the window; the rest are far.
        val ranges = sweep90(0 to Double.NaN, 1 to Double.NaN, 5 to 2.0)
        val report = detector.detect(ranges, headingRobotRad = 0.0, nowMs = 1_000L)
        assertEquals(BlockageStatus.OK, report.status)
        assertFalse("a missing echo must not become a 0-distance obstacle", report.detected)
        assertEquals(2.0, report.nearestRangeM, 1e-9)
    }

    @Test
    fun staleOrDisabledSweepsAreNotVerdicts() {
        assertEquals(BlockageStatus.NO_SWEEP, detector.detect(null, 0.0, 1_000L).status)
        assertEquals(
            BlockageStatus.LIDAR_DISABLED,
            detector.detect(sweep90(0 to 0.1, enabled = false), 0.0, 1_000L).status,
        )
        assertEquals(
            BlockageStatus.STALE_SWEEP,
            detector.detect(sweep90(0 to 0.1, fresh = false), 0.0, 1_000L).status,
        )
    }

    @Test
    fun wallClockAgeBeyondLimitInvalidatesTheSweep() {
        val sweep = sweep90(0 to 0.1, sweepAtMs = 1_000L, receivedAtMs = 1_000L)
        assertEquals(BlockageStatus.STALE_SWEEP, detector.detect(sweep, 0.0, nowMs = 2_000L).status)
        assertEquals(BlockageStatus.OK, detector.detect(sweep, 0.0, nowMs = 1_100L).status)
    }

    // ---- DynamicObstacleOverlay -------------------------------------------------

    @Test
    fun overlayMarksOnlyTheMeasuredEchoCellNotTheCrossedRay() {
        val grid = asciiGrid(*Array(10) { ".".repeat(20) })
        val pose = grid.poseAt(2, 5)
        val sweep = sweep90(0 to 1.5)
        val cells = DynamicObstacleOverlay.fromSweep(grid, pose, sweep, bins = setOf(0), maxRangeM = 1.5)
        assertEquals("only the echo surface is an obstacle, not the whole ray", 1, cells.size)
        val hit = cells.single()
        val (hx, hy) = grid.cellCenterWorld(hit.x, hit.y)
        val distance = kotlin.math.hypot(hx - pose.xM, hy - pose.yM)
        assertTrue("the marked cell must sit at the echo distance, got $distance m", distance > 1.3)
        // The floor between the robot and the echo is free space, never lethal.
        assertTrue("ray cells were marked as obstacles: $cells", cells.none { it.x < 15 })
        val robotCell = grid.worldToCell(pose.xM, pose.yM)!!
        assertFalse("the robot's own cell is never an obstacle", cells.contains(robotCell))
        for (cell in cells) {
            assertTrue("all cells must lie inside the grid", grid.inBounds(cell.x, cell.y))
        }
    }

    @Test
    fun overlaySkipsMissingEchoesAndFarEchoes() {
        val grid = asciiGrid(*Array(10) { ".".repeat(20) })
        val pose = grid.poseAt(2, 5)
        val missing = sweep90(0 to Double.NaN)
        assertTrue(DynamicObstacleOverlay.fromSweep(grid, pose, missing, setOf(0)).isEmpty())
        val far = sweep90(0 to 3.0)
        assertTrue("3 m echo beyond the 1.5 m overlay horizon is skipped",
            DynamicObstacleOverlay.fromSweep(grid, pose, far, setOf(0), maxRangeM = 1.5).isEmpty())
    }

    @Test
    fun aCloseEchoCannotSealEveryNeighbourOfTheRobot() {
        val grid = asciiGrid(*Array(13) { ".".repeat(24) }, resolutionM = 0.1)
        val pose = grid.poseAt(2, 5)
        val sweep = sweep90(0 to 0.25, 1 to 0.25, 2 to 0.25)
        val overlay = DynamicObstacleOverlay.fromSweep(grid, pose, sweep, setOf(0, 1, 2), 1.5)
        val start = grid.worldToCell(pose.xM, pose.yM)!!
        val costmap = PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = 0.30,
            overlay = overlay,
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
            selfExemptCenters = listOf(start),
            selfExemptRadiusCells = 3,
        )
        var open = 0
        for (dx in -1..1) for (dy in -1..1) {
            if (dx == 0 && dy == 0) continue
            val index = (start.y + dy) * grid.width + (start.x + dx)
            if (costmap.isFreeCell(unknownTraversable = false, index = index)) open++
        }
        assertTrue("the close echo sealed all 8 neighbours; open=$open", open > 0)
    }

    @Test
    fun localReplannerFindsAWayOutOfACloseEchoBubble() {
        val grid = asciiGrid(*Array(13) { ".".repeat(24) }, resolutionM = 0.1)
        val pose = grid.poseAt(2, 5, yawRad = 0.0)
        val request = LocalReplanRequest(
            grid = grid,
            robotPose = pose,
            goal = grid.cellWorld(20, 5),
            sweep = sweep90(0 to 0.25, 1 to 0.25, 2 to 0.25),
            headingRobotRad = 0.0,
            nowMs = 1_000L,
            // The shipped default footprint (0.30 m), the configuration that used
            // to inflate a 0.25 m echo back over every escape cell.
            planOptions = PlanOptions(),
        )
        val outcome = AStarLocalReplanner().replan(request)
        assertTrue("expected a route out of the bubble, got $outcome", outcome is LocalReplanOutcome.Replanned)
        val path = (outcome as LocalReplanOutcome.Replanned).path
        assertTrue("a two-cell path is not a way out", path.size > 2)
        assertEquals(20, path.last().cellX)
        assertEquals(5, path.last().cellY)
    }

    // ---- AStarLocalReplanner -----------------------------------------------------

    @Test
    fun localReplannerRoutesAroundTheDetectedObstacle() {
        val grid = asciiGrid(
            *Array(13) { ".".repeat(24) },
            resolutionM = 0.1,
        )
        // Robot at cell (2,5) facing +X; a close echo straight ahead at bin 0.
        val pose = grid.poseAt(2, 5, yawRad = 0.0)
        val request = LocalReplanRequest(
            grid = grid,
            robotPose = pose,
            goal = grid.cellWorld(20, 5),
            sweep = sweep90(0 to 0.30, 1 to 0.30, 2 to 0.30),
            headingRobotRad = 0.0,
            nowMs = 1_000L,
            planOptions = PlanOptions(robotRadiusM = 0.1),
        )
        val outcome = AStarLocalReplanner().replan(request)
        assertTrue("expected a replanned path, got $outcome", outcome is LocalReplanOutcome.Replanned)
        val replanned = outcome as LocalReplanOutcome.Replanned
        assertTrue(replanned.blockage.detected)
        assertTrue("the blocked sector must inject obstacle cells", replanned.injectedCells > 0)
        assertEquals(20, replanned.path.last().cellX)
        assertEquals(5, replanned.path.last().cellY)
        // The map itself is untouched: blocking lives only in the plan view.
        for (cell in DynamicObstacleOverlay.fromSweep(grid, pose, request.sweep!!, setOf(0, 1, 2), 1.5)) {
            assertFalse(
                "grid state at $cell was modified by replanning",
                grid.stateAt(cell.x, cell.y) == dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED,
            )
        }
    }

    @Test
    fun localReplannerReportsPlannerFailureWithItsCode() {
        // Wall of real obstacles in the map: no route exists at all.
        val rows = (0 until 13).map { rowIndex ->
            val y = 12 - rowIndex
            (0 until 24).joinToString("") { x -> if (x == 12) "#" else "." }
        }
        val wallGrid = asciiGrid(*rows.toTypedArray(), resolutionM = 0.1)
        val request = LocalReplanRequest(
            grid = wallGrid,
            robotPose = wallGrid.poseAt(2, 6),
            goal = wallGrid.cellWorld(20, 6),
            sweep = sweep90All(2.0),
            headingRobotRad = 0.0,
            nowMs = 1_000L,
        )
        val outcome = AStarLocalReplanner().replan(request)
        assertTrue(outcome is LocalReplanOutcome.Failed)
        val failed = outcome as LocalReplanOutcome.Failed
        assertEquals(PlanErrorCode.UNREACHABLE, failed.code)
        assertFalse(failed.blockage.detected)
    }

    @Test
    fun replannerRefusesWhenTheBlockageReportIsNotTrustworthy() {
        // Same free grid (no map obstacle): the old code planned straight through
        // and returned Replanned whenever the detector could not produce OK.
        val grid = asciiGrid(*Array(13) { ".".repeat(24) })
        val cases = listOf<LidarSweep?>(
            null,
            sweep90(0 to 0.2, enabled = false),
            sweep90(0 to 0.2, fresh = false),
            sweep90(0 to 0.2, sweepAtMs = 100L, receivedAtMs = 100L),
        )
        for (sweep in cases) {
            val request = LocalReplanRequest(
                grid = grid,
                robotPose = grid.poseAt(2, 6),
                goal = grid.cellWorld(20, 6),
                sweep = sweep,
                headingRobotRad = 0.0,
                nowMs = 1_000L,
            )
            val outcome = AStarLocalReplanner().replan(request)
            assertTrue(
                "a non-OK blockage report must not be used as a clear path; got $outcome",
                outcome is LocalReplanOutcome.Failed,
            )
            val failed = outcome as LocalReplanOutcome.Failed
            assertEquals(PlanErrorCode.UNREACHABLE, failed.code)
            assertTrue(
                "the refusal must name the detector status, got ${failed.detail}",
                failed.detail.contains(failed.blockage.status.name),
            )
        }
    }

    @Test
    fun clearSweepStillPlansWithoutInjection() {
        val grid = asciiGrid(*Array(13) { ".".repeat(24) })
        val request = LocalReplanRequest(
            grid = grid,
            robotPose = grid.poseAt(2, 6),
            goal = grid.cellWorld(20, 6),
            sweep = sweep90All(3.0),
            headingRobotRad = 0.0,
            nowMs = 1_000L,
        )
        val outcome = AStarLocalReplanner().replan(request) as LocalReplanOutcome.Replanned
        assertEquals(0, outcome.injectedCells)
        assertFalse(outcome.blockage.detected)
        assertEquals(20, outcome.path.last().cellX)
    }

    // ---- ObstacleRecoveryMachine -------------------------------------------------

    @Test
    fun blockedForLessThanTimeoutHolds() {
        val machine = ObstacleRecoveryMachine(RecoveryConfig(blockedTimeoutMs = 1_000))
        val blocked = BlockageReport(
            BlockageStatus.OK,
            listOf(BlockedRun(0, 1, 2, 0.2, 0.0)),
            nearestRangeM = 0.2,
        )
        machine.observe(blocked, nowMs = 500)
        assertEquals(RecoveryState.BLOCKED, machine.status.state)
        assertEquals(RecoveryAction.HOLD, machine.status.action)
        machine.tick(nowMs = 900)
        assertEquals(RecoveryAction.HOLD, machine.tick(nowMs = 900).action)
    }

    @Test
    fun timeoutRequestsReplanAndSuccessResumes() {
        val machine = ObstacleRecoveryMachine(RecoveryConfig(blockedTimeoutMs = 1_000))
        val blocked = BlockageReport(
            BlockageStatus.OK,
            listOf(BlockedRun(0, 1, 2, 0.2, 0.0)),
            nearestRangeM = 0.2,
        )
        machine.observe(blocked, nowMs = 500)
        val replan = machine.tick(nowMs = 1_600)
        assertEquals(RecoveryState.REPLANNING, replan.state)
        assertEquals(RecoveryAction.REPLAN, replan.action)
        assertEquals(1, replan.replansAttempted)

        val path = listOf(PlannedWaypoint(0.1, 0.1, 1, 1))
        val outcome = LocalReplanOutcome.Replanned(path, 3, blocked, "astar-overlay-v1")
        val after = machine.onReplan(outcome, nowMs = 1_600)
        assertEquals(RecoveryState.REPLANNED, after.state)
        assertEquals(RecoveryAction.RESUME, after.action)
        assertEquals(path, after.lastPath)
    }

    @Test
    fun clearAfterReplannedResumesAndResetsAttempts() {
        val machine = ObstacleRecoveryMachine(RecoveryConfig(blockedTimeoutMs = 1_000))
        val blocked = BlockageReport(BlockageStatus.OK, listOf(BlockedRun(0, 1, 2, 0.2, 0.0)), 0.2)
        machine.observe(blocked, nowMs = 0)
        machine.tick(nowMs = 1_000)
        machine.onReplan(LocalReplanOutcome.Replanned(emptyList(), 0, blocked, "x"), nowMs = 1_000)
        val clear = machine.observe(BlockageReport(BlockageStatus.OK), nowMs = 1_100)
        assertEquals(RecoveryState.CLEAR, clear.state)
        assertEquals(RecoveryAction.RESUME, clear.action)
        assertEquals(0, clear.replansAttempted)
    }

    @Test
    fun repeatedFailuresEndInStuck() {
        val machine = ObstacleRecoveryMachine(
            RecoveryConfig(blockedTimeoutMs = 1_000, replanCooldownMs = 200, maxReplans = 2),
        )
        val blocked = BlockageReport(BlockageStatus.OK, listOf(BlockedRun(0, 1, 2, 0.2, 0.0)), 0.2)
        machine.observe(blocked, nowMs = 0)

        machine.tick(nowMs = 1_000) // first attempt
        machine.onReplan(LocalReplanOutcome.Failed(PlanErrorCode.UNREACHABLE, "封死", blocked, "x"),
            nowMs = 1_000)
        assertEquals(RecoveryState.BLOCKED, machine.status.state)

        machine.tick(nowMs = 1_150)
        assertEquals(RecoveryAction.HOLD, machine.status.action)
        machine.tick(nowMs = 1_200) // cooldown elapsed -> second attempt
        assertEquals(RecoveryState.REPLANNING, machine.status.state)
        assertEquals(2, machine.status.replansAttempted)
        machine.onReplan(LocalReplanOutcome.Failed(PlanErrorCode.UNREACHABLE, "封死", blocked, "x"),
            nowMs = 1_200)

        assertEquals(RecoveryState.STUCK, machine.status.state)
        assertEquals(RecoveryAction.REPORT_STUCK, machine.status.action)
        assertTrue(machine.isStuck)
        // Stuck is sticky until an explicit reset.
        machine.observe(BlockageReport(BlockageStatus.OK), nowMs = 5_000)
        assertEquals(RecoveryState.STUCK, machine.status.state)
        assertEquals(RecoveryState.CLEAR, machine.reset().state)
    }

    @Test
    fun stuckIgnoresFurtherBlockageTicks() {
        val machine = ObstacleRecoveryMachine(RecoveryConfig(maxReplans = 0))
        val blocked = BlockageReport(BlockageStatus.OK, listOf(BlockedRun(0, 1, 2, 0.2, 0.0)), 0.2)
        machine.observe(blocked, nowMs = 0)
        val stuck = machine.tick(nowMs = 5_000)
        assertEquals(RecoveryState.STUCK, stuck.state)
        assertEquals(RecoveryAction.NONE, machine.tick(nowMs = 9_000).action)
    }

    @Test
    fun nonOkReportsNeverCreateOrClearABlockage() {
        val machine = ObstacleRecoveryMachine(RecoveryConfig(blockedTimeoutMs = 1_000))
        val stale = BlockageReport(BlockageStatus.STALE_SWEEP)
        machine.observe(stale, nowMs = 0)
        assertEquals(RecoveryState.CLEAR, machine.status.state)
        assertEquals(RecoveryAction.NONE, machine.status.action)
        assertTrue(machine.status.reason.contains("STALE_SWEEP"))
    }

    @Test
    fun staleOutcomeAfterClearIsIgnored() {
        val machine = ObstacleRecoveryMachine()
        val blocked = BlockageReport(BlockageStatus.OK, listOf(BlockedRun(0, 1, 2, 0.2, 0.0)), 0.2)
        machine.observe(blocked, nowMs = 0)
        machine.observe(BlockageReport(BlockageStatus.OK), nowMs = 100)
        assertEquals(RecoveryState.CLEAR, machine.status.state)
        val outcome = LocalReplanOutcome.Replanned(emptyList(), 0, blocked, "late")
        val after = machine.onReplan(outcome, nowMs = 200)
        assertEquals(RecoveryState.CLEAR, after.state)
        assertEquals(null, after.lastPath)
    }
}
