package dev.mibot.core.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bug these tests pin down was not a tuning problem: the scan plan restarted after
 * any command and expressed turns relative to the current heading, so a planner alignment
 * turn silently rotated every subsequent look further away from the goal.
 */
class LocalScanPlanTest {

    private fun deg(x: Double) = Math.toRadians(x)

    @Test fun firstLookAimsAtTheGoalWhenFacingIt() {
        val step = LocalScanPlan.next(goalHeadingRad = deg(0.0), currentHeadingRad = deg(0.0), index = 0)
        // Facing the goal already: no turn, just observe again.
        assertTrue(step is LocalScanPlan.Step.Aligned)
        assertEquals(1, (step as LocalScanPlan.Step.Aligned).nextIndex)
    }

    @Test fun theAlignmentTurnFromTheFieldRunDoesNotDriftTheNextLook() {
        // field15: goal at 0, robot ended up at +60 after +45,+45,-30, then looked +45 again.
        // The look after an alignment turn must still target the absolute +45 bearing.
        val step = LocalScanPlan.next(deg(0.0), deg(60.0), index = 1)
        assertTrue(step is LocalScanPlan.Step.Turn)
        val turn = step as LocalScanPlan.Step.Turn
        assertEquals(45, turn.offsetDeg)
        // From +60 to the +45 bearing is -15, not another +45.
        assertEquals(-15, turn.turnDeg)
    }

    @Test fun lookDirectionsAreAbsoluteNotCumulative() {
        // Whatever the robot's heading, the same index always means the same bearing.
        for (index in LocalScanPlan.OFFSETS_DEG.indices) {
            val goal = deg(30.0)
            val heading = deg(-70.0)
            val step = LocalScanPlan.next(goal, heading, index)
            val desired = LocalScanPlan.normalizeDegrees(30.0 + LocalScanPlan.OFFSETS_DEG[index])
            val trueDelta = LocalScanPlan.normalizeDegrees(desired - (-70.0))
            when (step) {
                is LocalScanPlan.Step.Turn -> {
                    // Rotation must land on the planned bearing, not merely head towards it.
                    val landed = LocalScanPlan.normalizeDegrees(-70.0 + step.turnDeg)
                    assertTrue(
                        "index $index: landed $landed expected $desired",
                        kotlin.math.abs(LocalScanPlan.normalizeDegrees(landed - desired)) <= 1.0)
                    assertTrue(
                        "index $index: sign must follow the true delta $trueDelta",
                        (step.turnDeg >= 0) == (trueDelta >= 0))
                }
                is LocalScanPlan.Step.Aligned ->
                    assertTrue(kotlin.math.abs(trueDelta) <= LocalScanPlan.ALIGNED_TOLERANCE_DEG)
                LocalScanPlan.Step.Exhausted, LocalScanPlan.Step.InvalidHeading -> {}
            }
        }
    }

    @Test fun bearingsWrapWithoutHugeTurns() {
        // Goal 178, heading -178: the naive difference is 356 degrees; crossing the seam is a
        // 4-degree move the other way, inside the aligned band.
        val step = LocalScanPlan.next(deg(178.0), deg(-178.0), index = 0)
        assertTrue(step is LocalScanPlan.Step.Aligned)
        // One that must actually turn across the seam: goal 160 from heading -170 is -30.
        val turning = LocalScanPlan.next(deg(160.0), deg(-170.0), index = 0)
        assertTrue(turning is LocalScanPlan.Step.Turn)
        assertEquals(-30, (turning as LocalScanPlan.Step.Turn).turnDeg)
    }

    @Test fun normalizeKeepsEverythingInHalfTurn() {
        assertEquals(-170.0, LocalScanPlan.normalizeDegrees(190.0), 1e-9)
        assertEquals(170.0, LocalScanPlan.normalizeDegrees(-190.0), 1e-9)
        assertEquals(0.0, LocalScanPlan.normalizeDegrees(360.0), 1e-9)
        assertEquals(-90.0, LocalScanPlan.normalizeDegrees(-90.0), 1e-9)
    }

    @Test fun aHalfTurnIsStillOneBoundedFiniteGoal() {
        // Looking backwards (180) from a robot facing the goal is the largest normalised
        // error; it must be carried as one finite turn rather than silently capped, or the
        // direction is never actually observed.
        val step = LocalScanPlan.next(deg(0.0), deg(0.0), index = LocalScanPlan.OFFSETS_DEG.indexOf(180))
        assertTrue(step is LocalScanPlan.Step.Turn)
        val turn = (step as LocalScanPlan.Step.Turn).turnDeg
        assertEquals(180, kotlin.math.abs(turn))
    }

    @Test fun shortTurnStillAdvancesThePlan() {
        // TURN_SHORT is an execution detail: the plan index must advance so the robot does
        // not retry the same absolute direction forever.
        val first = LocalScanPlan.next(deg(0.0), deg(0.0), index = 1)
        assertTrue(first is LocalScanPlan.Step.Turn)
        val advanced = (first as LocalScanPlan.Step.Turn).nextIndex
        assertEquals(2, advanced)
        // And the following entry is a different absolute bearing.
        val second = LocalScanPlan.next(deg(0.0), deg(43.0), index = advanced)
        if (second is LocalScanPlan.Step.Turn) {
            assertTrue(second.offsetDeg != first.offsetDeg)
        }
    }

    @Test fun runningOutOfDirectionsIsReported() {
        assertEquals(LocalScanPlan.Step.Exhausted,
            LocalScanPlan.next(deg(0.0), deg(0.0), LocalScanPlan.OFFSETS_DEG.size))
    }

    @Test(timeout = 2_000)
    fun nonFiniteHeadingsAreBoundedAndFailClosed() {
        assertEquals(LocalScanPlan.Step.InvalidHeading,
            LocalScanPlan.next(Double.NaN, 0.0, 0))
        assertEquals(LocalScanPlan.Step.InvalidHeading,
            LocalScanPlan.next(0.0, Double.NaN, 0))
        assertEquals(LocalScanPlan.Step.InvalidHeading,
            LocalScanPlan.next(Double.POSITIVE_INFINITY, 0.0, 0))
        assertEquals(LocalScanPlan.Step.InvalidHeading,
            LocalScanPlan.next(0.0, Double.NEGATIVE_INFINITY, 0))
        // The normaliser used to spin forever on an infinite value. It must terminate and
        // report NaN rather than a usable bearing.
        assertTrue(LocalScanPlan.normalizeDegrees(Double.POSITIVE_INFINITY).isNaN())
        assertTrue(LocalScanPlan.normalizeDegrees(Double.NEGATIVE_INFINITY).isNaN())
        assertTrue(LocalScanPlan.normalizeDegrees(Double.NaN).isNaN())
        // Large finite bearings still wrap in one step.
        assertEquals(0.0, LocalScanPlan.normalizeDegrees(720.0), 1e-9)
        assertEquals(-10.0, LocalScanPlan.normalizeDegrees(350.0), 1e-9)
    }
}
