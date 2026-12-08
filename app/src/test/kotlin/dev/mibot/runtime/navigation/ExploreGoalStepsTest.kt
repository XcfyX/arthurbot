package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-A2 pure frontier-target -> finite-step conversion. Only TURN and MOVE exist in this batch;
 * the 45°/1.4 m case is re-judged as one 45° TURN plus one 800 mm MOVE, and 150° is split 90+60.
 */
class ExploreGoalStepsTest {

    @Test fun `45 degree 1_4 m target is one 45 turn then one 800 mm move`() {
        val first = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = 1.0, targetY = 1.0,
            pwm = 80,
        )
        assertEquals(1, first.size)
        val turn = first.single() as EspFiniteGoal.Step.Turn
        assertEquals(45, turn.degrees)

        // After the ESP executed the turn the chassis faces the target; the next step is a
        // straight move capped at 800 mm (uncalibrated maxMoveMm).
        val second = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, Math.toRadians(45.0)),
            targetX = 1.0, targetY = 1.0,
            pwm = 80,
        )
        val move = second.single() as EspFiniteGoal.Step.Move
        assertEquals(800, move.millimetres)
        assertEquals(80, move.pwm)
    }

    @Test fun `150 degrees is split into 90 plus 60 across two steps`() {
        val first = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = -0.866, targetY = 0.5,
            pwm = 80,
        )
        assertEquals(90, (first.single() as EspFiniteGoal.Step.Turn).degrees)

        val second = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, Math.toRadians(90.0)),
            targetX = -0.866, targetY = 0.5,
            pwm = 80,
        )
        assertEquals(60, (second.single() as EspFiniteGoal.Step.Turn).degrees)
    }

    @Test fun `a heading offset inside the 15 degree switch threshold moves directly`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = 1.0, targetY = 0.1,
            pwm = 90,
        )
        assertEquals(1, steps.size)
        assertTrue(steps.single() is EspFiniteGoal.Step.Move)
    }

    @Test fun `an aligned target becomes one move capped at 800 mm by default`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = 2.0, targetY = 0.0,
            pwm = 90,
        )
        val move = steps.single() as EspFiniteGoal.Step.Move
        assertEquals(800, move.millimetres)
        assertEquals(90, move.pwm)
    }

    @Test fun `geometryCalibrated unlocks the 1000 mm move cap`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = 2.0, targetY = 0.0,
            pwm = 90,
            geometryCalibrated = true,
        )
        assertEquals(1000, (steps.single() as EspFiniteGoal.Step.Move).millimetres)
    }

    @Test fun `a larger single-turn cap is configurable but still one step`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D(0.0, 0.0, 0.0),
            targetX = -0.866, targetY = 0.5,
            pwm = 90,
            maxSingleTurnDeg = 180,
        )
        assertEquals(150, (steps.single() as EspFiniteGoal.Step.Turn).degrees)
    }

    @Test fun `exploration never emits an ARC step`() {
        for (bearingDeg in listOf(20, 45, 75, 120, 179, -30, -90)) {
            val steps = ExploreGoalSteps.plan(
                pose = Pose2D(0.0, 0.0, 0.0),
                targetX = 1.0 * Math.cos(Math.toRadians(bearingDeg.toDouble())),
                targetY = 1.0 * Math.sin(Math.toRadians(bearingDeg.toDouble())),
                pwm = 90,
            )
            assertEquals(1, steps.size)
            assertTrue("bearing $bearingDeg must be TURN or MOVE", steps.single() !is EspFiniteGoal.Step.Arc)
        }
    }

    @Test fun `the produced step is accepted by the ESP command encoder`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D(0.2, -0.1, Math.toRadians(90.0)),
            targetX = 0.2, targetY = 0.6,
            pwm = 80,
        )
        assertEquals(1, steps.size)
        assertTrue(steps.single() is EspFiniteGoal.Step.Move)
        assertNotNull(EspFiniteGoal.encode(id = 17, steps = steps))
    }

    @Test fun `a target inside the single-move floor yields no step instead of MOVE 0`() {
        val steps = ExploreGoalSteps.plan(
            pose = Pose2D.IDENTITY,
            targetX = 0.005, targetY = 0.0,
            pwm = 90,
        )
        assertTrue("a sub-10mm move must not be emitted", steps.isEmpty())
    }

    @Test fun `non-finite target or pose yields no step`() {
        assertTrue(ExploreGoalSteps.plan(Pose2D.IDENTITY, Double.NaN, 0.0, pwm = 90).isEmpty())
        assertTrue(ExploreGoalSteps.plan(
            Pose2D(Double.NaN, 0.0, 0.0), 1.0, 0.0, pwm = 90,
        ).isEmpty())
    }
}
