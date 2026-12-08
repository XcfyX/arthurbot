package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnHomePlannerTest {

    private val planner = GlobalPathPlanner()

    private fun openGrid() = asciiGrid(*Array(20) { ".".repeat(20) })

    @Test
    fun noRecordedStartIsAnExplicitNoHomeFailure() {
        val result = ReturnHomePlanner(planner).planReturn(
            openGrid(), Pose2D(0.5, 0.5, 0.0), PlanOptions(robotRadiusM = 0.0),
        )
        assertTrue(result is PlanResult.Failure)
        assertEquals(PlanErrorCode.NO_HOME, (result as PlanResult.Failure).code)
    }

    @Test
    fun nonFiniteStartPoseIsRejectedAndDoesNotOverwriteTheRecord() {
        val returner = ReturnHomePlanner(planner)
        assertTrue(returner.rememberStart(Pose2D(0.3, 0.3, 0.0)))
        assertFalse(returner.rememberStart(Pose2D(Double.NaN, 0.0, 0.0)))
        assertEquals(0.3, returner.homePose!!.xM, 1e-9)
    }

    @Test
    fun returnPathEndsAtTheRecordedStartCell() {
        val grid = openGrid()
        val returner = ReturnHomePlanner(planner)
        val home = grid.poseAt(2, 2, yawRad = 0.0)
        returner.rememberStart(home)
        val current = grid.poseAt(15, 15, yawRad = Math.toRadians(45.0))

        val result = returner.planReturn(grid, current, PlanOptions(robotRadiusM = 0.0))
        assertTrue(result is PlanResult.Success)
        val success = result as PlanResult.Success
        // Plan starts at the current pose and ends at the recorded start cell.
        assertEquals(15, success.waypoints.first().cellX)
        assertEquals(15, success.waypoints.first().cellY)
        assertEquals(2, success.waypoints.last().cellX)
        assertEquals(2, success.waypoints.last().cellY)
        // 13 cells on each axis at 0.1 m, measured along the smoothed path.
        assertTrue(success.pathLengthM > 1.5)
    }

    @Test
    fun atHomeUsesTheConfiguredTolerance() {
        val returner = ReturnHomePlanner(planner)
        returner.rememberStart(Pose2D(1.0, 1.0, 0.0))
        assertTrue(returner.atHome(Pose2D(1.1, 1.0, 0.0), toleranceM = 0.15))
        assertFalse(returner.atHome(Pose2D(1.2, 1.0, 0.0), toleranceM = 0.15))
        assertFalse(returner.atHome(Pose2D(1.0, 1.0, 0.0), toleranceM = Double.NaN))
    }

    @Test
    fun wallBetweenCurrentAndHomeYieldsThePlannerErrorCode() {
        val rows = (0 until 20).map { rowIndex ->
            val y = 19 - rowIndex
            (0 until 20).joinToString("") { x -> if (x == 10) "#" else "." }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val returner = ReturnHomePlanner(planner)
        returner.rememberStart(grid.poseAt(2, 2))
        val result = returner.planReturn(grid, grid.poseAt(15, 2), PlanOptions(robotRadiusM = 0.0))
        assertTrue(result is PlanResult.Failure)
        assertEquals(PlanErrorCode.UNREACHABLE, (result as PlanResult.Failure).code)
    }

    @Test
    fun dynamicOverlayAppliesToTheReturnTripToo() {
        val grid = openGrid()
        val returner = ReturnHomePlanner(planner)
        returner.rememberStart(grid.poseAt(2, 5))
        val overlay = (0..9).map { y -> GridCell(8, y) }
        val result = returner.planReturn(
            grid, grid.poseAt(16, 5), PlanOptions(robotRadiusM = 0.0), overlay,
        )
        assertTrue(result is PlanResult.Success)
        for (waypoint in (result as PlanResult.Success).waypoints) {
            assertFalse(overlay.contains(GridCell(waypoint.cellX, waypoint.cellY)))
        }
    }

    @Test
    fun wallAdjacentUnmappedStartIsStillReachable() {
        // 20x20 at 0.1 m. y = 2 is a free corridor with an occupied cell at x = 0,
        // and the recorded start (1,2) was never mapped (the mapper never writes
        // the robot's own cell). With a 0.20 m footprint the whole corridor end is
        // inside the wall's inflation ring, so the goal needs the standing-position
        // exemption — and the trip must still be real.
        val rows = (0 until 20).map { rowIndex ->
            val y = 19 - rowIndex
            when (y) {
                2 -> "#?" + ".".repeat(18)
                else -> "?".repeat(20)
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val home = grid.poseAt(1, 2)
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(1, 2))

        val returner = ReturnHomePlanner(planner)
        returner.rememberStart(home)
        val result = returner.planReturn(grid, grid.poseAt(17, 2), PlanOptions(robotRadiusM = 0.20))
        assertTrue("expected a return route, got $result", result is PlanResult.Success)
        val success = result as PlanResult.Success
        assertEquals(1, success.waypoints.last().cellX)
        assertEquals(2, success.waypoints.last().cellY)
        // Planning is read-only: the exemption must not have written the map.
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(1, 2))
    }

    @Test
    fun anUnknownGoalWithoutTheHomeExemptionIsStillRefused() {
        // Control: the same grid through the bare planner keeps the strict rule.
        val rows = (0 until 20).map { rowIndex ->
            val y = 19 - rowIndex
            when (y) {
                2 -> "#?" + ".".repeat(18)
                else -> "?".repeat(20)
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val result = planner.plan(
            grid = grid,
            start = grid.poseAt(17, 2),
            goal = WorldPoint(grid.cellWorld(1, 2).xM, grid.cellWorld(1, 2).yM),
            options = PlanOptions(robotRadiusM = 0.20),
        )
        assertTrue(result is PlanResult.Failure)
        assertEquals(PlanErrorCode.GOAL_UNKNOWN, (result as PlanResult.Failure).code)
    }

    @Test
    fun clearHomeRemovesTheRecord() {
        val returner = ReturnHomePlanner(planner)
        returner.rememberStart(Pose2D(0.4, 0.4, 0.0))
        returner.clearHome()
        assertNull(returner.homePose)
        val result = returner.planReturn(openGrid(), Pose2D(0.6, 0.6, 0.0))
        assertEquals(PlanErrorCode.NO_HOME, (result as PlanResult.Failure).code)
    }

    @Test
    fun alreadyHomeReturnsASingleWaypoint() {
        val grid = openGrid()
        val returner = ReturnHomePlanner(planner)
        val home = grid.poseAt(5, 5)
        returner.rememberStart(home)
        val result = returner.planReturn(grid, home, PlanOptions(robotRadiusM = 0.0))
        assertTrue(result is PlanResult.Success)
        assertEquals(1, (result as PlanResult.Success).waypoints.size)
    }
}
