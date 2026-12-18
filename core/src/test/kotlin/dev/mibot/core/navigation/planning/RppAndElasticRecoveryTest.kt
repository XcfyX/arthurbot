package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

/**
 * Unit & regression tests for continuous path tracking and narrow-passage recovery:
 * - RegulatedPurePursuitController: rotate-to-heading, curvature regulation, narrow-gap slowdown, goal stop
 * - ElasticContactRecovery: bumper patch injection, backup + clearer-side detour turn, max-attempt abort
 * - GotoRoutePlanner: flexible 20x15cm narrow-passage planning threads a 30cm gap that strict 0.20m rejects
 */
class RppAndElasticRecoveryTest {

    @Test
    fun regulatedPurePursuitHandlesRotationCurvatureClearanceAndArrival() {
        val rpp = RegulatedPurePursuitController()
        val straightPath = listOf(
            PlannedWaypoint(0.0, 0.0, 0, 0),
            PlannedWaypoint(1.0, 0.0, 20, 0),
            PlannedWaypoint(2.0, 0.0, 40, 0),
        )

        // 1. Facing 90 deg away -> rotate-to-heading in place (vx == 0, wz < 0 to turn right toward 0 rad)
        val rotCmd = rpp.computeCommand(
            pose = Pose2D(0.0, 0.0, PI / 2),
            path = straightPath,
            dtSec = 0.2,
        )
        assertEquals(PursuitPhase.ROTATE_TO_PATH, rotCmd.phase)
        assertEquals(0.0, rotCmd.vxMps, 1e-6)
        assertTrue("Should rotate clockwise toward +X", rotCmd.wzRadPs < -0.2)

        // 2. Aligned straight tracking: open corridor vs. narrow gap (0.12m clearance)
        rpp.reset()
        var openCmd = VelocityCommand2D(0.0, 0.0, PursuitPhase.STOPPED_UNSAFE)
        repeat(5) {
            openCmd = rpp.computeCommand(
                pose = Pose2D(0.2, 0.0, 0.0),
                path = straightPath,
                minObstacleClearanceM = 1.0,
                dtSec = 0.2,
            )
        }
        rpp.reset()
        var narrowCmd = VelocityCommand2D(0.0, 0.0, PursuitPhase.STOPPED_UNSAFE)
        repeat(5) {
            narrowCmd = rpp.computeCommand(
                pose = Pose2D(0.2, 0.0, 0.0),
                path = straightPath,
                minObstacleClearanceM = 0.12,
                dtSec = 0.2,
            )
        }
        assertEquals(PursuitPhase.TRACKING, openCmd.phase)
        assertTrue(
            "Narrow-gap clearance must slow linear speed (${narrowCmd.vxMps} < ${openCmd.vxMps})",
            narrowCmd.vxMps < openCmd.vxMps * 0.75,
        )

        // 3. Within goal tolerance -> ARRIVED with zero velocity
        val arrivedCmd = rpp.computeCommand(
            pose = Pose2D(1.98, 0.01, 0.02),
            path = straightPath,
            targetYawRad = 0.0,
            dtSec = 0.2,
        )
        assertEquals(PursuitPhase.ARRIVED, arrivedCmd.phase)
        assertEquals(0.0, arrivedCmd.vxMps, 1e-6)
        assertEquals(0.0, arrivedCmd.wzRadPs, 1e-6)
    }

    @Test
    fun elasticContactRecoveryInjectsBumperPatchAndTurnsTowardClearerSide() {
        val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05)
        val recovery = ElasticContactRecovery(maxConsecutiveContacts = 3)
        val pose = Pose2D(0.0, 0.0, 0.0)

        // Left side has 0.80m clearance, right side has 0.18m -> must back up and turn left (+deg)
        val plan1 = recovery.planRecovery(pose, grid, leftClearanceM = 0.80, rightClearanceM = 0.18)
        assertFalse(plan1.shouldAbort)
        assertEquals(1, plan1.attemptNumber)
        assertTrue(plan1.backupDistanceM in 0.08..0.14)
        assertTrue("Must turn left toward clearer side", plan1.detourTurnDeg > 20.0)
        assertTrue("Must inject front bumper obstacle cells", plan1.injectedObstacleCells.isNotEmpty())
        assertTrue(
            "Injected bumper cells must be written directly into OccupancyGrid as OCCUPIED",
            plan1.injectedObstacleCells.all { c ->
                grid.stateAt(c.x, c.y) == dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED
            },
        )

        // Right side clearer -> must turn right (-deg)
        val plan2 = recovery.planRecovery(pose, grid, leftClearanceM = 0.15, rightClearanceM = 0.90)
        assertFalse(plan2.shouldAbort)
        assertEquals(2, plan2.attemptNumber)
        assertTrue("Must turn right toward clearer side", plan2.detourTurnDeg < -20.0)

        // 3rd attempt still allowed; 4th consecutive attempt without progress must abort
        val plan3 = recovery.planRecovery(pose, grid, leftClearanceM = 0.50, rightClearanceM = 0.50)
        assertFalse(plan3.shouldAbort)
        val plan4 = recovery.planRecovery(pose, grid, leftClearanceM = 0.50, rightClearanceM = 0.50)
        assertTrue("Exceeding max consecutive attempts must abort", plan4.shouldAbort)
        assertEquals(0.0, plan4.backupDistanceM, 1e-6)
    }

    @Test
    fun gotoRoutePlannerFlexibleNarrowPassageThreadsNarrowGapThatStrictRejects() {
        // Build a 4m x 4m (80 x 80 at 5cm) grid with a vertical wall at x=40 having a 30cm (6-cell) doorway.
        val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05, originXM = -2.0, originYM = -2.0)
        val cells = ByteArray(80 * 80) { 0 } // all FREE
        for (y in 0 until 80) {
            if (y !in 37..42) { // 6 cells * 5cm = 30cm doorway
                cells[y * 80 + 40] = 100 // OCCUPIED wall
            }
        }
        grid.importInt8(cells)

        val start = Pose2D(-0.80, 0.0, 0.0)
        val goal = WorldPoint(0.80, 0.0)

        // Strict 0.20m inflation (4 cells each side = 40cm blocked) cannot pass a 30cm gap
        val strict = GotoRoutePlanner.plan(
            grid = grid,
            pose = start,
            goal = goal,
            options = GotoRoutePlanner.Options(
                robotRadiusM = GotoRoutePlanner.ROBOT_RADIUS_M,
                flexibleNarrowPassage = false,
            ),
        )
        assertTrue("Strict 0.20m radius should reject 30cm doorway, got $strict", strict is GotoRoute.Rejected)

        // Flexible 20x15cm narrow-passage mode (0.10m hard core + 0.22m soft preference) must thread it!
        val flexible = GotoRoutePlanner.plan(
            grid = grid,
            pose = start,
            goal = goal,
            options = GotoRoutePlanner.Options(
                robotRadiusM = GotoRoutePlanner.ROBOT_RADIUS_M,
                flexibleNarrowPassage = true,
            ),
        )
        assertTrue("Flexible narrow-passage mode must find a path through 30cm doorway, got $flexible", flexible is GotoRoute.Ready)
        assertTrue(
            "isSegmentClear must agree with flexibleNarrowPassage through 30cm doorway",
            GotoRoutePlanner.isSegmentClear(
                grid = grid,
                from = start,
                to = goal,
                options = GotoRoutePlanner.Options(
                    robotRadiusM = GotoRoutePlanner.ROBOT_RADIUS_M,
                    flexibleNarrowPassage = true,
                ),
            ),
        )
    }
}
