package dev.mibot.core.sensor

import dev.mibot.core.motion.ImuFeedback

/**
 * The single place where a `SENSORSTATUS` reply becomes the Runtime's view of rotation.
 *
 * It exists so the rule "unavailable is not zero" is enforced once, in one expression, rather than being
 * remembered at every call site. No controller reads the result today; see [ImuFeedback.useInControl].
 */
fun SensorStatus.toImuFeedback(): ImuFeedback {
    if (!ok) return ImuFeedback.unavailable(reason)
    val imu = this.imu ?: return ImuFeedback.unavailable("IMU_ABSENT")
    if (!imu.present) return ImuFeedback.unavailable(imu.reason)
    if (!imu.valid) return ImuFeedback.unavailable(imu.reason)
    val hasMotion = imu.headingDeg != null || imu.yawRateDps != null
    return ImuFeedback(
        // The firmware reports an absolute heading; the delta is computed by ImuTurnTracker.
        headingDeltaDeg = null,
        headingDeg = imu.headingDeg,
        yawRateDps = imu.yawRateDps,
        valid = hasMotion,
        reason = if (hasMotion) imu.reason else "NO_MOTION_DATA",
        atMs = imu.atMs,
    )
}
