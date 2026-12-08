package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.LocalCameraMount
import dev.mibot.core.navigation.LocalMetricObstacle
import dev.mibot.core.navigation.LocalMetricObstacleProjection
import dev.mibot.runtime.perception.CameraObstacleHit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Frame-freshness and obstacle geometry for the stop-and-reobserve navigator, kept pure so both
 * the deadlines and the fail-closed boundaries are testable without a camera or an ESP.
 */
internal object VisionObstacleGuard {
    /**
     * The freshness window for a depth navigation frame. It must match the window the navigator
     * itself uses to decide the frame is usable ([VisionAutonomyController] camera check): a frame
     * older than this may no longer describe the space the robot is about to enter.
     */
    const val NAV_FRAME_MAX_AGE_MS = 2_700L

    /**
     * Free gap the body needs in front of its swept outline. Measured from the nearest visible
     * obstacle surface to the body's circumscribed radius, not from the robot centre.
     */
    const val FORWARD_GAP_M = 0.32

    /**
     * Is the frame still allowed to justify motion? A missing frame is not usable. The upper bound
     * is inclusive so the exact [NAV_FRAME_MAX_AGE_MS] stays usable, matching the camera check.
     */
    fun frameUsable(ageMs: Long?): Boolean = ageMs != null && ageMs in 0..NAV_FRAME_MAX_AGE_MS

    /**
     * Would this finite step put the body into an observed obstacle?
     *
     * Fail-closed: an unusable frame, an invalid footprint or an obstacle with non-finite geometry
     * counts as imminent. A turn keeps using the in-place rotation sweep; a translation uses the
     * forward corridor, which must account for the body radius and the obstacle's own radius.
     */
    fun imminent(
        step: EspFiniteGoal.Step,
        obstacles: List<CameraObstacleHit>,
        mount: LocalCameraMount,
        footprintRadiusM: Double,
        frameAgeMs: Long?,
        calibrationVerified: Boolean = true,
    ): Boolean {
        if (!frameUsable(frameAgeMs) || !calibrationVerified) return true
        if (!footprintRadiusM.isFinite() || footprintRadiusM <= 0.0) return true
        return obstacles.any { hit ->
            val metric = LocalMetricObstacle(hit.range, hit.bearingRad, hit.radiusM,
                hit.dynamic, calibrationVerified = calibrationVerified)
            if (!listOf(hit.range.minMeters, hit.range.maxMeters, hit.bearingRad, hit.radiusM,
                    mount.forwardM, mount.leftM, mount.yawRad)
                    .all { it.isFinite() } || hit.radiusM < 0.0) {
                true
            } else if (step is EspFiniteGoal.Step.Turn) {
                LocalMetricObstacleProjection.overlapsRotation(mount, metric, footprintRadiusM)
            } else {
                forwardThreat(hit, mount, footprintRadiusM)
            }
        }
    }

    /**
     * Forward corridor test: the nearest measured surface on the camera ray is projected into the
     * robot frame. The robot is blocked when that surface is closer to the body's swept circle than
     * [FORWARD_GAP_M] **and** its lateral offset is within the body radius plus the obstacle radius.
     *
     * The old check compared the raw range with a fixed 0.32 m and a fixed bearing band. It ignored
     * the body entirely, so a large chassis could start moving with less than its own front edge
     * clear, and a large obstacle just outside the fixed bearing band was not counted at all.
     */
    fun forwardThreat(hit: CameraObstacleHit, mount: LocalCameraMount, footprintRadiusM: Double): Boolean {
        if (!listOf(mount.forwardM, mount.leftM, mount.yawRad, hit.bearingRad, hit.radiusM,
                hit.range.minMeters, hit.range.maxMeters, footprintRadiusM)
                .all { it.isFinite() } || footprintRadiusM <= 0.0 || hit.radiusM < 0.0) {
            return true
        }
        val angle = mount.yawRad + hit.bearingRad
        // Closest point of the measured ray segment to the robot centre, exactly as the rotation
        // check does, so an uncertain range still uses its pessimistically close end.
        val along = (-(mount.forwardM * cos(angle) + mount.leftM * sin(angle)))
            .coerceIn(hit.range.minMeters, hit.range.maxMeters)
        val x = mount.forwardM + along * cos(angle)
        val y = mount.leftM + along * sin(angle)
        // A point behind the robot cannot be hit by moving forward.
        if (x < 0.0) return false
        val surfaceDistance = hypot(x, y)
        val gap = surfaceDistance - footprintRadiusM
        return gap <= FORWARD_GAP_M &&
            abs(y) <= footprintRadiusM + hit.radiusM
    }
}

/**
 * Tracks whether a finite ESP goal may already have been accepted.
 *
 * The navigator must stop the ESP globally if it is cancelled while [VisionEspTransport.sendGoalOnce]
 * is still suspended. `sendGoalOnce` persists the task ID and may already have reached the ESP, so
 * the state has to be armed *before* the suspension, not set after the call returns. Any exception,
 * including cancellation, settles it immediately; the outer `finally` settles it again idempotently
 * so no cancellation timing can skip the global STOP.
 */
internal class VisionGoalStopFence(private val globalStop: () -> Unit) {
    private val mayHaveGoal = AtomicBoolean(false)

    /** Arm the fence, then run the submission. Nothing sent yet is still treated as possibly sent. */
    suspend fun <T> attempt(submission: suspend () -> T): T {
        mayHaveGoal.set(true)
        try {
            return submission()
        } catch (t: Throwable) {
            // Preserve the original failure even if the best-effort STOP also fails; the outer finally
            // gets another chance because settle() re-arms the fence on a failed stop.
            runCatching { settle() }
            throw t
        }
    }

    /** The response (or a query) proved no goal was accepted; a later settle sends nothing extra. */
    fun confirmNoGoal() { mayHaveGoal.set(false) }

    /** Send one global STOP if a goal may be live, and clear the fence. Safe to call repeatedly. */
    fun settle() {
        if (!mayHaveGoal.compareAndSet(true, false)) return
        try {
            globalStop()
        } catch (t: Throwable) {
            mayHaveGoal.set(true)
            throw t
        }
    }
}
