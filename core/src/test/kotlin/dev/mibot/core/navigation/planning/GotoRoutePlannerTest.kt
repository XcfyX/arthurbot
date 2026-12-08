package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure App-side fixed-goal route decisions. No Android, no transport, no motion:
 * every case is a synthetic occupancy grid.
 */
class GotoRoutePlannerTest {

    @Test fun `a straight free corridor is LOS-pruned to start and goal`() {
        val grid = corridor()
        val route = GotoRoutePlanner.plan(
            grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0),
        )
        assertTrue("route must be planned: $route", route is GotoRoute.Ready)
        val ready = route as GotoRoute.Ready
        assertEquals("a straight corridor must be string-pulled to <= 2 waypoints",
            2, ready.waypoints.size)
        val goal = ready.waypoints.last()
        assertEquals(35, goal.cellX)
        assertEquals(10, goal.cellY)
        assertTrue(ready.pathLengthM in 2.9..3.1)
    }

    @Test fun `a goal in an occupied cell is refused as GOAL_BLOCKED`() {
        val grid = corridor()
        mark(grid, 35, 10, OccupancyGrid.OCCUPIED_BYTE)
        val route = GotoRoutePlanner.plan(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0))
        assertEquals(GotoRejectReason.GOAL_BLOCKED, (route as GotoRoute.Rejected).reason)
    }

    @Test fun `a goal in an unknown cell is refused as GOAL_UNKNOWN`() {
        val grid = corridor()
        mark(grid, 35, 10, OccupancyGrid.UNKNOWN_BYTE)
        val route = GotoRoutePlanner.plan(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0))
        assertEquals(GotoRejectReason.GOAL_UNKNOWN, (route as GotoRoute.Rejected).reason)
    }

    @Test fun `a wall between start and a free goal is refused as NO_PATH`() {
        val grid = twoRooms()
        val route = GotoRoutePlanner.plan(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.0, 1.0))
        assertEquals(GotoRejectReason.NO_PATH, (route as GotoRoute.Rejected).reason)
    }

    @Test fun `an occupied start cell is refused as START_BLOCKED`() {
        val grid = corridor()
        mark(grid, 5, 10, OccupancyGrid.OCCUPIED_BYTE)
        val route = GotoRoutePlanner.plan(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0))
        assertEquals(GotoRejectReason.START_BLOCKED, (route as GotoRoute.Rejected).reason)
    }

    @Test fun `a remembered home pose may keep an unknown standing cell`() {
        val grid = corridor()
        // The chassis' own departure cell was never written by the mapper.
        mark(grid, 35, 10, OccupancyGrid.UNKNOWN_BYTE)
        assertTrue(
            "a normal selected point may not target that cell",
            GotoRoutePlanner.plan(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0))
                is GotoRoute.Rejected,
        )
        val home = GotoRoutePlanner.plan(
            grid,
            Pose2D(0.5, 1.0, 0.0),
            WorldPoint(3.5, 1.0),
            GotoRoutePlanner.Options(rememberedStandingPose = true),
        )
        assertTrue("a recorded standing pose is exempt from the unknown goal rule: $home",
            home is GotoRoute.Ready)
        assertEquals(35, (home as GotoRoute.Ready).waypoints.last().cellX)
    }

    @Test fun `LOS recheck is true on an open corridor and false across a wall`() {
        val open = corridor()
        assertTrue(GotoRoutePlanner.isSegmentClear(open, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0)))
        val walled = twoRooms()
        assertFalse(GotoRoutePlanner.isSegmentClear(walled, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.0, 1.0)))
    }

    @Test fun `LOS recheck accepts a remembered home's own unknown standing cell`() {
        val grid = corridor()
        mark(grid, 35, 10, OccupancyGrid.UNKNOWN_BYTE)
        assertFalse(
            "a normal selected goal may not be reached through an unknown cell",
            GotoRoutePlanner.isSegmentClear(grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0)),
        )
        assertTrue(
            "the home goal is the standing cell and keeps its exemption",
            GotoRoutePlanner.isSegmentClear(
                grid, Pose2D(0.5, 1.0, 0.0), WorldPoint(3.5, 1.0),
                GotoRoutePlanner.Options(rememberedStandingPose = true),
            ),
        )
    }

    @Test fun `invalid coordinates are refused before any planning`() {
        val route = GotoRoutePlanner.plan(
            corridor(), Pose2D(0.5, 1.0, 0.0), WorldPoint(Double.NaN, 1.0),
        )
        assertEquals(GotoRejectReason.INVALID_GOAL, (route as GotoRoute.Rejected).reason)
    }

    @Test
    fun `snapUnreachableGoal projects out-of-bounds, inflated, and walled goals onto nearest reachable cell`() {
        val grid = twoRooms()
        val start = Pose2D(0.55, 1.05, 0.0)
        val snapOpts = GotoRoutePlanner.Options(robotRadiusM = 0.20, snapUnreachableGoal = true)

        // 1. Out-of-bounds goal far to the right -> snaps to right edge of room 1 (x <= 1.6)
        val oob = GotoRoutePlanner.plan(grid, start, WorldPoint(10.0, 1.05), snapOpts)
        assertTrue("expected Ready for OOB snap, got $oob", oob is GotoRoute.Ready)
        val oobReady = oob as GotoRoute.Ready
        assertTrue("expected snappedGoal for OOB", oobReady.snappedGoal != null)
        assertTrue("snapped x=${oobReady.snappedGoal!!.xM}", oobReady.snappedGoal!!.xM in 1.2..1.6)

        // 2. Goal inside wall/disconnected room 2 -> snaps to nearest reachable cell in room 1
        val walled = GotoRoutePlanner.plan(grid, start, WorldPoint(3.0, 1.05), snapOpts)
        assertTrue("expected Ready for walled snap, got $walled", walled is GotoRoute.Ready)
        val walledReady = walled as GotoRoute.Ready
        assertTrue("expected snappedGoal for walled", walledReady.snappedGoal != null)
        assertTrue("must stay in reachable room 1: ${walledReady.snappedGoal}", walledReady.snappedGoal!!.xM <= 1.6)

        // 3. Goal inside obstacle inflation ring -> snaps outside inflation ring
        mark(grid, 10, 10, OCCUPIED.toInt())
        val inflated = GotoRoutePlanner.plan(grid, start, WorldPoint(1.05, 1.05), snapOpts)
        assertTrue("expected Ready for inflated snap, got $inflated", inflated is GotoRoute.Ready)
        val inflatedReady = inflated as GotoRoute.Ready
        assertTrue("expected snappedGoal for inflated", inflatedReady.snappedGoal != null)
        assertTrue("expected non-empty waypoints", inflatedReady.waypoints.isNotEmpty())
    }

    // ---------------------------------------------------------------- fixtures

    private fun corridor(): OccupancyGrid {
        val cells = ByteArray(GRID_W * GRID_H) { UNKNOWN }
        for (x in 0 until GRID_W) {
            cells[row(9, x)] = FREE
            cells[row(10, x)] = FREE
        }
        return OccupancyGrid.fromInt8(cells, GRID_W, GRID_H, RES, 0.0, 0.0)
    }

    private fun twoRooms(): OccupancyGrid {
        val cells = ByteArray(GRID_W * GRID_H) { UNKNOWN }
        for (y in 0 until GRID_H) {
            for (x in 0..15) cells[row(y, x)] = FREE
            for (x in 24 until GRID_W) cells[row(y, x)] = FREE
            for (x in 20..22) cells[row(y, x)] = OCCUPIED
        }
        return OccupancyGrid.fromInt8(cells, GRID_W, GRID_H, RES, 0.0, 0.0)
    }

    private fun mark(grid: OccupancyGrid, x: Int, y: Int, value: Int) {
        val cells = grid.exportInt8()
        cells[row(y, x)] = value.toByte()
        grid.importInt8(cells)
    }

    private fun row(y: Int, x: Int): Int = y * GRID_W + x

    private companion object {
        const val GRID_W = 40
        const val GRID_H = 20
        const val RES = 0.1
        val UNKNOWN = OccupancyGrid.UNKNOWN_BYTE.toByte()
        val FREE = OccupancyGrid.FREE_BYTE.toByte()
        val OCCUPIED = OccupancyGrid.OCCUPIED_BYTE.toByte()
    }
}
