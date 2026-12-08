package dev.mibot.core.motion

/**
 * What the Runtime may know about the robot's own rotation, and nothing it may act on.
 *
 * This type exists so that a later encoder-plus-gyro yaw loop has a defined input shape; it deliberately
 * stops there. No controller reads it today. Automatic correction of heading, and any automatic stop
 * driven by a sensor, remain switched off until a supervised run on the real chassis authorises them —
 * the owner's instruction, and [ImuFeedback.useInControl] exists to make that state visible rather than
 * implied.
 *
 * The same rule as everywhere else: [headingDeltaDeg] is `null` when nothing was measured. A yaw
 * controller that treats `null` as zero would steer to correct an error it never observed.
 */
data class ImuFeedback(
    /** Heading change since the previous feedback frame, degrees. `null` = unavailable. */
    val headingDeltaDeg: Double?,
    /** Absolute integrated heading, degrees within ±180. Integration, so it drifts. */
    val headingDeg: Double?,
    /** Rotation rate about the vertical axis, degrees/second. */
    val yawRateDps: Double?,
    /** `true` only when the frame behind these numbers was valid. */
    val valid: Boolean,
    /** Stable token from the firmware: `NONE` when valid, otherwise why not. */
    val reason: String,
    /** Firmware timestamp of the sample, milliseconds since boot. */
    val atMs: Long?,
) {
    /**
     * Whether a motion controller may consume this. Always `false`: enabling it is a separate, authorised
     * change, and keeping the flag here means nobody has to guess whether the loop is live.
     */
    val useInControl: Boolean get() = false

    companion object {
        fun unavailable(reason: String) = ImuFeedback(null, null, null, false, reason, null)
    }
}
