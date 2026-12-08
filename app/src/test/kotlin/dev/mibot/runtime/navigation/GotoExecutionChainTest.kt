package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.core.navigation.planning.PlannedWaypoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure route -> primitive slicing checks: the execution chain's TURN/MOVE caps and
 * the arrival radius, driven by an ideal chassis. It uses the same production
 * [ExploreGoalSteps.plan] and [ExplorePathMath.nextWaypointIndex] the coordinator
 * calls, so a change to either rule is caught here without an ESP.
 */
class GotoExecutionChainTest {

    @Test fun `a 1_5 m straight route is two moves, the first capped at 800 mm`() {
        val steps = slice(Pose2D.IDENTITY, route(0.0, 0.0, 1.5, 0.0))
        assertTrue("a straight route must move", steps.isNotEmpty())
        assertTrue("no turn is needed", steps.none { it is EspFiniteGoal.Step.Turn })
        assertEquals(800, (steps.first() as EspFiniteGoal.Step.Move).millimetres)
        assertTrue("every move stays within the 800 mm uncalibrated cap",
            steps.filterIsInstance<EspFiniteGoal.Step.Move>().all { it.millimetres <= 800 })
        assertTrue("the last move reaches the goal cell",
            steps.filterIsInstance<EspFiniteGoal.Step.Move>().last().millimetres == 700)
    }

    @Test fun `a 150 degree bearing is split into 90 plus 60 degree turns`() {
        val goalX = 1.5 * cos(Math.toRadians(150.0))
        val goalY = 1.5 * sin(Math.toRadians(150.0))
        val steps = slice(Pose2D.IDENTITY, route(0.0, 0.0, goalX, goalY))
        val turns = steps.filterIsInstance<EspFiniteGoal.Step.Turn>()
        assertTrue("the bearing must be turned first", turns.size >= 2)
        assertEquals(90, turns[0].degrees)
        assertEquals(60, turns[1].degrees)
        assertTrue("no turn may exceed 90 degrees",
            turns.all { kotlin.math.abs(it.degrees) <= 90 })
        assertNotNull(EspFiniteGoal.encode(1, listOf(turns[0])))
    }

    @Test fun `a waypoint just inside 300 mm is already arrived, just outside needs one step`() {
        val goal = PlannedWaypoint(0.29, 0.0, 0, 0)
        assertNull("<=300 mm is inside the final arrival radius",
            ExplorePathMath.nextWaypointIndex(listOf(goal), Pose2D.IDENTITY))
        assertTrue(ExploreGoalSteps.plan(Pose2D.IDENTITY, 0.29, 0.0, pwm = 90).isNotEmpty())

        val farther = PlannedWaypoint(0.31, 0.0, 0, 0)
        assertEquals(0, ExplorePathMath.nextWaypointIndex(listOf(farther), Pose2D.IDENTITY))
        val step = ExploreGoalSteps.plan(
            Pose2D.IDENTITY, farther.xM, farther.yM, pwm = 90).single()
        assertEquals(310, (step as EspFiniteGoal.Step.Move).millimetres)
    }

    @Test fun `a waypoint already passed behind the chassis is never selected again`() {
        val path = listOf(
            PlannedWaypoint(0.0, 0.0, 0, 0),
            PlannedWaypoint(1.0, 0.0, 1, 0),
            PlannedWaypoint(2.0, 0.0, 2, 0),
        )
        // After a step the chassis stands 0.8 m ahead: a fresh scan would regress to
        // the 0 m anchor (that is the exploration-round scan), but the goto chain
        // only scans forward from its cursor.
        assertEquals(0, ExplorePathMath.nextWaypointIndex(path, Pose2D(0.8, 0.0, 0.0)))
        assertEquals(2, ExplorePathMath.nextWaypointIndexFrom(path, 1, Pose2D(0.8, 0.0, 0.0)))
        assertEquals(1, ExplorePathMath.nextWaypointIndexFrom(path, 1, Pose2D(0.5, 0.0, 0.0)))
        assertEquals(2, ExplorePathMath.nextWaypointIndexFrom(path, 1, Pose2D(1.1, 0.0, 0.0)))
    }

    @Test fun `a sub-10 mm waypoint yields no primitive instead of a zero move`() {
        assertTrue(ExploreGoalSteps.plan(Pose2D.IDENTITY, 0.005, 0.0, pwm = 90).isEmpty())
    }

    @Test fun `every produced primitive is accepted by the ESP encoder`() {
        for (bearing in listOf(0, 20, 45, 90, 150, 180, -60)) {
            val steps = slice(
                Pose2D.IDENTITY,
                route(0.0, 0.0, 1.5 * cos(Math.toRadians(bearing.toDouble())),
                    1.5 * sin(Math.toRadians(bearing.toDouble()))),
                maxIters = 64,
            )
            steps.forEachIndexed { index, step ->
                assertNotNull("bearing $bearing step $index must encode",
                    EspFiniteGoal.encode(index + 1, listOf(step)))
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun route(fromX: Double, fromY: Double, toX: Double, toY: Double): List<PlannedWaypoint> =
        listOf(
            PlannedWaypoint(fromX, fromY, 0, 0),
            PlannedWaypoint(toX, toY, 1, 0),
        )

    /** Ideal chassis: follows every TURN/MOVE exactly, as the ESP is asked to do. */
    private fun slice(
        start: Pose2D,
        waypoints: List<PlannedWaypoint>,
        maxIters: Int = 64,
    ): List<EspFiniteGoal.Step> {
        var pose = start
        var index = 0
        val out = ArrayList<EspFiniteGoal.Step>()
        repeat(maxIters) {
            index = ExplorePathMath.nextWaypointIndexFrom(waypoints, index, pose) ?: return out
            val waypoint = waypoints[index]
            val step = ExploreGoalSteps.plan(
                pose = pose,
                targetX = waypoint.xM,
                targetY = waypoint.yM,
                pwm = 90,
            ).singleOrNull() ?: return out
            out += step
            pose = when (step) {
                is EspFiniteGoal.Step.Turn -> pose.copy(
                    yawRad = PoseMath.normalizeAngle(
                        pose.yawRad + Math.toRadians(step.degrees.toDouble())),
                )
                is EspFiniteGoal.Step.Move -> pose.copy(
                    xM = pose.xM + step.millimetres / 1000.0 * cos(pose.yawRad),
                    yM = pose.yM + step.millimetres / 1000.0 * sin(pose.yawRad),
                )
                is EspFiniteGoal.Step.Arc -> error("goto must never emit ARC")
            }
        }
        return out
    }
}
