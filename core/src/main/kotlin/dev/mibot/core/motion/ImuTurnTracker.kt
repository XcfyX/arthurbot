package dev.mibot.core.motion

/**
 * Tracks heading change across [ImuFeedback] frames.
 *
 * Pure arithmetic on numbers that were already measured, so it can be tested without a robot: it never
 * reads a sensor, never decides anything and never touches a motor.
 *
 * The two cases that matter are both about *not* inventing rotation. A missing frame leaves the last
 * heading delta alone instead of contributing zero, because zero is a claim that the robot did not turn.
 * And a heading that wraps past ±180 is unwrapped, because the difference between +179° and -179° is two
 * degrees of rotation, not 358.
 */
class ImuTurnTracker(private val maxGapMs: Long = 1_000L) {

    var headingDeltaDeg: Double? = null
        private set
    var yawRateDps: Double? = null
        private set

    private var previousHeading: Double? = null
    private var previousAtMs: Long? = null

    /** Feed one frame. Returns true when this frame advanced the rotation estimate. */
    fun update(feedback: ImuFeedback): Boolean {
        if (!feedback.valid || feedback.headingDeg == null) {
            // Unavailable is not zero. Drop the accumulated delta rather than reporting a stale one as live.
            headingDeltaDeg = null
            yawRateDps = null
            previousHeading = null
            previousAtMs = null
            return false
        }
        val at = feedback.atMs
        val heading = feedback.headingDeg
        val lastHeading = previousHeading
        val lastAt = previousAtMs

        previousHeading = heading
        previousAtMs = at
        yawRateDps = feedback.yawRateDps

        if (at == null || lastAt == null || lastHeading == null) {
            // First frame: there is no interval to integrate over, so there is no delta yet.
            headingDeltaDeg = null
            return false
        }
        if (at - lastAt > maxGapMs) {
            // A gap longer than the tracker accepts means the estimator was starved; the rotation in
            // between is unknown, so claim nothing.
            headingDeltaDeg = null
            return false
        }
        headingDeltaDeg = shortestArc(lastHeading, heading)
        return true
    }

    fun reset() {
        headingDeltaDeg = null
        yawRateDps = null
        previousHeading = null
        previousAtMs = null
    }

    companion object {
        /** Signed rotation from [from] to [to] in degrees, taken the short way round. */
        fun shortestArc(from: Double, to: Double): Double {
            var d = (to - from) % 360.0
            if (d > 180.0) d -= 360.0
            if (d < -180.0) d += 360.0
            return d
        }
    }
}
