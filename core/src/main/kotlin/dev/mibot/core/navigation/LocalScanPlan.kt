package dev.mibot.core.navigation

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Where to look next when the planner cannot find a route.
 *
 * The previous state machine kept a list of *relative* turns (+45, +45, -45, ...) and
 * restarted that list after any command. Both halves were wrong:
 *
 *  - Relative turns assume nothing else rotates the robot, but the planner's own
 *    alignment turn does. Field run 15 executed +45, +45, an alignment -30, then +45
 *    again: net +105 degrees away from the goal, ending up looking at a bed.
 *  - Skipping progress on a TURN is right, but resetting to zero meant the plan had no
 *    memory of which directions had already been observed.
 *
 * So a look direction is an absolute bearing relative to the goal, and the turn to reach
 * it is always computed from the measured heading. Rotating for any other reason
 * therefore cannot desynchronise the plan: the next look still aims at the same absolute
 * direction.
 */
object LocalScanPlan {
    /**
     * Look directions relative to the goal bearing, in degrees, most useful first.
     *
     * 0 is the goal itself. It is kept in the list rather than assumed: a run that starts
     * already facing the goal must still be able to record "looked straight ahead", and
     * [next] skips it without a turn when the robot happens to be aligned.
     */
    val OFFSETS_DEG: List<Int> = listOf(0, 45, -45, 90, -90, 135, -135, 180)

    /**
     * Below this the direction counts as already observed: turning a couple of degrees
     * buys no new view, and commanding it would burn a finite goal on nothing.
     */
    const val ALIGNED_TOLERANCE_DEG = 8.0

    sealed interface Step {
        /** Already looking that way; consume the entry and observe again. */
        data class Aligned(val nextIndex: Int, val offsetDeg: Int) : Step

        /**
         * Rotate by [turnDeg] (positive = counter-clockwise) then observe.
         *
         * The angle is the full normalised difference, not a capped step: capping it at 60
         * degrees used to leave the robot 40 degrees short of a 100-degree look while still
         * consuming the plan entry, so the direction was never actually observed. The firmware
         * completes large single turns (−120 deg measured at −119.7 deg), so a bounded finite
         * goal is the right carrier for the whole angle.
         */
        data class Turn(val turnDeg: Int, val nextIndex: Int, val offsetDeg: Int) : Step

        /** Every planned direction has been observed. */
        data object Exhausted : Step

        /** A heading was NaN or infinite: no turn can be derived, so no motion may be issued. */
        data object InvalidHeading : Step
    }

    /**
     * @param goalHeadingRad bearing from the run origin to the goal.
     * @param currentHeadingRad measured heading right now, not the heading at plan time.
     * @param index position in [OFFSETS_DEG] to consider.
     */
    fun next(goalHeadingRad: Double, currentHeadingRad: Double, index: Int): Step {
        if (index !in OFFSETS_DEG.indices) return Step.Exhausted
        // Fail closed on a non-finite heading: NaN made every aligned comparison false and reached
        // roundToInt, while an infinite heading made the normaliser loop without progress.
        if (!goalHeadingRad.isFinite() || !currentHeadingRad.isFinite()) return Step.InvalidHeading
        val offset = OFFSETS_DEG[index]
        val desired = goalHeadingRad + Math.toRadians(offset.toDouble())
        val delta = normalizeDegrees(Math.toDegrees(desired - currentHeadingRad))
        if (abs(delta) <= ALIGNED_TOLERANCE_DEG) {
            return Step.Aligned(index + 1, offset)
        }
        return Step.Turn(delta.roundToInt(), index + 1, offset)
    }

    /** Bearings wrap; without this a 350-degree error would command a huge turn. */
    fun normalizeDegrees(raw: Double): Double {
        // Non-finite values cannot be normalised and must never enter a while loop: neither
        // `NaN > 180` nor `Inf - 360` ever becomes false. NaN is returned explicitly so callers
        // must treat it as invalid rather than as a usable bearing.
        if (!raw.isFinite()) return Double.NaN
        val deg = raw % 360.0
        return when {
            deg > 180.0 -> deg - 360.0
            deg <= -180.0 -> deg + 360.0
            else -> deg
        }
    }

    /** Bearing from one point to another, for anchoring the plan to the goal. */
    fun headingTo(fromXM: Double, fromYM: Double, toXM: Double, toYM: Double): Double =
        atan2(toYM - fromYM, toXM - fromXM)
}
