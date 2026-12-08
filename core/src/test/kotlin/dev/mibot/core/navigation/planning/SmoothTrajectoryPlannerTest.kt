package dev.mibot.core.navigation.planning

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class SmoothTrajectoryPlannerTest {

    private fun openRoom(
        widthCells: Int = 120,
        heightCells: Int = 120,
        resolutionM: Double = 0.05,
        occupiedRect: Pair<IntRange, IntRange>? = null,
    ): OccupancyGrid {
        val cells = ByteArray(widthCells * heightCells) { 0 } // 0 = FREE in Int8 occupancy encoding
        if (occupiedRect != null) {
            for (y in occupiedRect.second) {
                for (x in occupiedRect.first) {
                    cells[y * widthCells + x] = 100 // 100 = OCCUPIED
                }
            }
        }
        return OccupancyGrid.fromInt8(
            payload = cells,
            width = widthCells,
            height = heightCells,
            resolutionM = resolutionM,
            originXM = -(widthCells * resolutionM) / 2.0,
            originYM = -(heightCells * resolutionM) / 2.0,
        )
    }

    /** Forward-simulates a list of EspFiniteGoal steps in 2D to verify exact geometric endpoint accuracy. */
    private fun simulate(start: Pose2D, steps: List<EspFiniteGoal.Step>): Pose2D {
        var x = start.xM
        var y = start.yM
        var yaw = start.yawRad
        for (step in steps) {
            when (step) {
                is EspFiniteGoal.Step.Turn -> {
                    yaw = PoseMath.angleDelta(0.0, yaw + Math.toRadians(step.degrees.toDouble()))
                }
                is EspFiniteGoal.Step.Move -> {
                    val dist = step.millimetres / 1000.0
                    x += cos(yaw) * dist
                    y += sin(yaw) * dist
                }
                is EspFiniteGoal.Step.Arc -> {
                    val r = step.radiusMm / 1000.0
                    val sweepRad = Math.toRadians(step.degrees.toDouble())
                    val left = step.degrees > 0
                    val centerDir = yaw + if (left) PI * 0.5 else -PI * 0.5
                    val cx = x + cos(centerDir) * r
                    val cy = y + sin(centerDir) * r
                    val startTheta = kotlin.math.atan2(y - cy, x - cx)
                    val endTheta = startTheta + sweepRad
                    x = cx + cos(endTheta) * r
                    y = cy + sin(endTheta) * r
                    yaw = PoseMath.angleDelta(0.0, yaw + sweepRad)
                }
            }
        }
        return Pose2D(x, y, yaw)
    }

    @Test
    fun lShapedPathBecomesContinuousMoveArcMoveWithoutStopping() {
        val grid = openRoom()
        val start = Pose2D(0.0, 0.0, 0.0)
        val waypoints = listOf(
            PlannedWaypoint(0.0, 0.0, 60, 60),
            PlannedWaypoint(1.0, 0.0, 80, 60),
            PlannedWaypoint(1.0, 1.0, 80, 80),
        )
        val plan = SmoothTrajectoryPlanner.plan(grid, start, waypoints, startIndex = 1)
        assertNotNull(plan)
        plan!!

        assertTrue("Expected continuous rolling with zero in-place turns, got ${plan.steps}", plan.isContinuousRolling)
        assertEquals(0, plan.turnCount)
        assertEquals(1, plan.arcCount)
        assertTrue(plan.steps.any { it is EspFiniteGoal.Step.Arc })
        assertNotNull(EspFiniteGoal.encode(101, plan.steps))

        val end = simulate(start, plan.steps)
        val errM = hypot(end.xM - 1.0, end.yM - 1.0)
        assertTrue("Expected final position within 4 cm of (1,1), got err=${errM}m end=$end", errM < 0.04)
        val headingErrDeg = abs(Math.toDegrees(PoseMath.angleDelta(end.yawRad, PI * 0.5)))
        assertTrue("Expected final heading ~90 deg, got err=$headingErrDeg", headingErrDeg < 2.0)
    }

    @Test
    fun sCurveProducesMultiArcContinuousChain() {
        val grid = openRoom()
        val start = Pose2D(0.0, 0.0, 0.0)
        val waypoints = listOf(
            PlannedWaypoint(0.0, 0.0, 60, 60),
            PlannedWaypoint(0.7, 0.0, 74, 60),
            PlannedWaypoint(0.7, 0.7, 74, 74),
            PlannedWaypoint(1.4, 0.7, 88, 74),
        )
        val plan = SmoothTrajectoryPlanner.plan(
            grid,
            start,
            waypoints,
            startIndex = 1,
            options = SmoothTrajectoryOptions(maxSegments = 8, maxHorizonM = 3.0),
        )
        assertNotNull(plan)
        plan!!

        assertTrue("Expected continuous multi-arc S-curve, got ${plan.steps}", plan.isContinuousRolling)
        assertEquals(2, plan.arcCount)
        val arcs = plan.steps.filterIsInstance<EspFiniteGoal.Step.Arc>()
        assertTrue("Expected left then right arc", arcs[0].degrees > 0 && arcs[1].degrees < 0)

        val end = simulate(start, plan.steps)
        val errM = hypot(end.xM - 1.4, end.yM - 0.7)
        assertTrue("Expected S-curve endpoint within 5 cm of (1.4,0.7), got err=${errM}m", errM < 0.05)
    }

    @Test
    fun moderateInitialHeadingErrorUsesDubinsLeadInArc() {
        val grid = openRoom()
        val start = Pose2D(0.0, 0.0, Math.toRadians(-35.0))
        val waypoints = listOf(
            PlannedWaypoint(0.0, 0.0, 60, 60),
            PlannedWaypoint(1.0, 0.0, 80, 60),
        )
        val plan = SmoothTrajectoryPlanner.plan(grid, start, waypoints, startIndex = 1)
        assertNotNull(plan)
        plan!!

        assertTrue("Expected smooth lead-in arc without stopping to turn, got ${plan.steps}", plan.isContinuousRolling)
        assertEquals(1, plan.arcCount)
        assertTrue(plan.steps.first() is EspFiniteGoal.Step.Arc)

        val end = simulate(start, plan.steps)
        val errM = hypot(end.xM - 1.0, end.yM - 0.0)
        assertTrue("Expected lead-in arc + straight to hit (1.0, 0.0) within 4 cm, got err=${errM}m", errM < 0.04)
    }

    @Test
    fun tightCornerObstacleFallsBackSafelyToMoveAndTurn() {
        // Sharp 120-degree corner with an inner obstacle at x=0.45..0.80m, y=0.25..0.60m:
        // both straight legs stay >=0.25m clear of the wall, while even the smallest R=0.18m
        // inner fillet arc cuts into the 0.20m HARD-inflated obstacle zone.
        val grid = openRoom(occupiedRect = (69..76) to (65..72))
        val start = Pose2D(0.0, 0.0, 0.0)
        val waypoints = listOf(
            PlannedWaypoint(0.0, 0.0, 60, 60),
            PlannedWaypoint(1.2, 0.0, 84, 60),
            PlannedWaypoint(0.6, 1.04, 72, 81),
        )
        val plan = SmoothTrajectoryPlanner.plan(
            grid,
            start,
            waypoints,
            startIndex = 1,
            options = SmoothTrajectoryOptions(robotRadiusM = 0.20, maxSegments = 6, maxHorizonM = 3.0),
        )
        assertNotNull(plan)
        plan!!
        // Corner fillet was blocked by the inflated inner wall, so planner must fall back to Turn.
        assertEquals(0, plan.arcCount)
        assertTrue("Expected safe fallback Turn, got ${plan.steps}", plan.turnCount >= 1)
    }
}
