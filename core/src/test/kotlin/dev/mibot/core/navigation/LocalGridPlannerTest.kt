package dev.mibot.core.navigation

import org.junit.Assert.*
import org.junit.Test

class LocalGridPlannerTest {
    private val start = LocalGridWaypoint(.05, .05)
    private val goal = LocalGridWaypoint(.65, .05)

    @Test fun unknownCellsNeverBecomeAPath() {
        val grid = RollingLocalGrid(widthCells = 20, heightCells = 20)
        grid.updatePose(0.0, 0.0, "boot1")
        assertNull(LocalGridPlanner(grid).plan(start, goal, 300, "boot1", .1))
    }

    @Test fun measuredFreeSpaceCanRouteAroundBlockerWithFootprintPadding() {
        val grid = RollingLocalGrid(widthCells = 20, heightCells = 20)
        grid.updatePose(0.0, 0.0, "boot1")
        val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 1000, .9)
        for (x in -8..8) for (y in -8..8) {
            assertTrue(grid.observe((x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free))
        }
        val planner = LocalGridPlanner(grid)
        assertNotNull(planner.plan(start, goal, 300, "boot1", .1))
        val blocked = LocalGridEvidence(LocalCellState.BLOCKED, PassabilitySource.CAMERA_2D, 200, 1000, .9)
        grid.observe(.35, .05, "boot1", LocalGridLayer.STATIC, blocked)
        val path = planner.plan(start, goal, 300, "boot1", .1)
        assertNotNull(path)
        assertTrue(path!!.any { it.yM !in -.06..0.16 })
    }

    @Test fun partialPlanAdvancesOnlyThroughConfirmedFreeCells() {
        val grid = RollingLocalGrid()
        grid.updatePose(0.0, 0.0, "boot1")
        val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 1000, .9)
        for (x in -6..7) for (y in -6..6)
            grid.observe((x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free)
        val farGoal = LocalGridWaypoint(1.55, .05)
        assertEquals(LocalCellState.UNKNOWN,
            grid.sample(farGoal.xM, farGoal.yM, 300, "boot1").state)
        assertNull(LocalGridPlanner(grid).plan(start, farGoal, 300, "boot1", .12))
        val partial = LocalGridPlanner(grid).plan(start, farGoal, 300, "boot1",
            .12, allowPartialGoal = true)
        assertNotNull("reach observed frontier, never the unknown destination", partial)
        assertTrue(partial!!.size > 1)
        assertTrue(partial.last().xM > start.xM + .15)
        assertTrue(partial.last().xM < 1.0)
        assertEquals(LocalCellState.FREE,
            grid.sample(partial.last().xM, partial.last().yM, 300, "boot1").state)
    }

    @Test fun partialPlanNeverInventsFreeSpaceOutOfUnknown() {
        val grid = RollingLocalGrid()
        grid.updatePose(0.0, 0.0, "boot1")
        val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 1000, .9)
        for (x in -1..1) for (y in -1..1)
            grid.observe((x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free)
        assertNull(LocalGridPlanner(grid).plan(start, LocalGridWaypoint(1.25, .05),
            300, "boot1", .10, allowPartialGoal = true))
    }

    @Test fun expiredMapOrChangedEpochDoesNotProducePath() {
        val grid = RollingLocalGrid(widthCells = 20, heightCells = 20)
        grid.updatePose(0.0, 0.0, "boot1")
        val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 200, .9)
        for (x in -8..8) for (y in -8..8) grid.observe(
            (x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free)
        val planner = LocalGridPlanner(grid)
        assertNotNull(planner.plan(start, goal, 150, "boot1", .1))
        assertNull(planner.plan(start, goal, 201, "boot1", .1))
        grid.updatePose(0.0, 0.0, "boot2")
        assertNull(planner.plan(start, goal, 150, "boot2", .1))
    }
    @Test fun standingFloorMayBeUnknownButBlockedStillWins() {
        val grid = RollingLocalGrid()
        grid.updatePose(0.0, 0.0, "boot1")
        val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 1000, .9)
        for (x in 2..8) for (y in -3..3)
            grid.observe((x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free)
        val partial = LocalGridPlanner(grid).plan(start, LocalGridWaypoint(1.3, .05),
            300, "boot1", .1, allowPartialGoal = true)
        assertNotNull("a verified corridor beyond the standing chassis is usable", partial)
        assertTrue(partial!!.last().xM > start.xM + .15)
        val blocked = free.copy(state = LocalCellState.BLOCKED, observedAtMs = 200)
        grid.observe(.05, .05, "boot1", LocalGridLayer.DYNAMIC, blocked)
        assertNull(LocalGridPlanner(grid).plan(start, LocalGridWaypoint(1.3, .05),
            300, "boot1", .1, allowPartialGoal = true))
    }

}
