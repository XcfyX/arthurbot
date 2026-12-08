package dev.mibot.core.navigation

import dev.mibot.core.link.EspFiniteGoal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Stateless next step for a receding-horizon, short-segment ESP navigator.
 * Only LocalGridPlanner's explicitly observed FREE corridor can produce a MOVE.
 * Completion, STOP, link ownership, and frame freshness remain caller obligations.
 */
object LocalAutonomySteps {
    sealed interface Decision {
        data object Arrived : Decision
        data class NoRoute(val reason: String) : Decision
        data class Command(val step: EspFiniteGoal.Step, val detail: String) : Decision
    }

    fun next(
        grid: RollingLocalGrid,
        pose: LocalRobotPose,
        goal: LocalGridWaypoint,
        nowMs: Long,
        footprintRadiusM: Double,
        pwm: Int = 90,
        /**
         * How old the pose may be. BLE odometry arrives near 5 Hz with a ~210 ms
         * conservative sample age, so 300 ms rejects healthy samples and the navigator
         * sits in STALE_POSE forever. The caller owns this bound.
         */
        maxPoseAgeMs: Long = 300L,
    ): Decision {
        if (pwm !in 60..125 || nowMs < pose.timestampMs ||
            nowMs - pose.timestampMs > maxPoseAgeMs || nowMs < 0 ||
            !goal.xM.isFinite() || !goal.yM.isFinite() ||
            !pose.xM.isFinite() || !pose.yM.isFinite()) {
            return Decision.NoRoute("STALE_POSE_OR_INVALID_SETTING")
        }
        // A NaN heading makes every `abs(delta) > 6.0` comparison false, which used to fall straight
        // through to a forward MOVE. An infinite heading made the normaliser loop forever. Neither
        // pose may produce motion: fail closed with a reason the operator can read.
        if (!pose.headingRad.isFinite()) return Decision.NoRoute("INVALID_HEADING")
        val remaining = hypot(goal.xM - pose.xM, goal.yM - pose.yM)
        if (remaining < 0.12) return Decision.Arrived
        if (remaining > 2.8) return Decision.NoRoute("OUTSIDE_LOCAL_GOAL_HORIZON")
        val path = LocalGridPlanner(grid).plan(
            LocalGridWaypoint(pose.xM, pose.yM), goal, nowMs, pose.epoch,
            footprintRadiusM, allowPartialGoal = true)
            ?: return Decision.NoRoute("NO_VERIFIED_FREE_CORRIDOR")
        val nextWaypoint = path.drop(1).firstOrNull()
            ?: return Decision.NoRoute("PATH_HAS_NO_FORWARD_STEP")
        val targetHeading = atan2(nextWaypoint.yM - pose.yM, nextWaypoint.xM - pose.xM)
        val delta = angleDegrees(targetHeading - pose.headingRad)
        if (abs(delta) > 6.0) {
            // Stop-and-observe turns, never a long blind multi-segment TASK.
            val degrees = delta.coerceIn(-30.0, 30.0).roundToInt()
            return Decision.Command(EspFiniteGoal.Step.Turn(degrees),
                "TURN_THEN_OBSERVE")
        }
        val toWaypoint = hypot(nextWaypoint.xM - pose.xM, nextWaypoint.yM - pose.yM)
        // Stop within a single local cell-to-cell segment and observe again.
        val millimetres = (minOf(0.12, toWaypoint, remaining) * 1000.0).roundToInt()
        if (millimetres < 10) return Decision.NoRoute("SUBCENTIMETRE_STEP")
        return Decision.Command(EspFiniteGoal.Step.Move(millimetres, pwm),
            "MOVE_THEN_OBSERVE")
    }

    private fun angleDegrees(rawRadians: Double): Double {
        if (!rawRadians.isFinite()) return Double.NaN
        // One modulo keeps this bounded even if a caller reaches it without the heading guard.
        val wrapped = (rawRadians * 180.0 / PI) % 360.0
        return when {
            wrapped > 180.0 -> wrapped - 360.0
            wrapped < -180.0 -> wrapped + 360.0
            else -> wrapped
        }
    }
}
