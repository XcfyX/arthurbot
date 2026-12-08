package dev.mibot.core.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Deterministic degrees -> per-side encoder-count conversion for the A2 "turn a precise angle" skill.
 *
 * This is the **outer, angle-shaped half** of the turn path. It owns exactly one conversion:
 *
 * ```
 * arc per wheel = |angle| * trackWidth / 2      (a body rotating in place traces a circle per wheel)
 * counts        = arc * countsPerMetre
 * ```
 *
 * and then hands the two magnitudes to [DistanceCounts.turn], which owns the sign convention and the
 * firmware's floor/ceiling/rate checks. Splitting it that way keeps one source of truth for the wire
 * shape: this class never builds a four-wheel vector itself.
 *
 * **Software path only.** The counts-per-revolution figure, the wheel diameter and the track width are
 * all placeholder parameters — the track width in particular is an owner measurement recorded in
 * `firmware/motor-bench/motor_bench/Config.h` with no pose declaration behind it. A plan produced here
 * must never be presented as a verified physical angle, and `COUNT_TARGET_HARDWARE_QUALIFIED` remains
 * false. Tests therefore assert determinism, monotonicity and refusal behaviour — never angular
 * accuracy, which needs a qualified device window.
 */
object TurnAngle {
    /**
     * Nominal distance between the left and right wheel contact lines, in metres.
     *
     * Placeholder: taken from the existing firmware candidate parameters
     * (`Config.h`, owner measurement 146 mm) and **not** independently re-measured on the Android side.
     * Every angle computed from it inherits that uncertainty, which is why no test asserts accuracy.
     */
    const val NOMINAL_TRACK_WIDTH_M = 0.146

    /**
     * How a body rotating in place converts an angle into counts.
     *
     * [drive] is reused from [DistanceCounts.Calibration] rather than re-declared, so the distance and
     * angle paths can never disagree about counts per metre.
     */
    data class TurnCalibration(
        val drive: DistanceCounts.Calibration = DistanceCounts.Calibration(),
        val trackWidthM: Double = NOMINAL_TRACK_WIDTH_M,
    ) {
        /** Whether this calibration can produce a finite, positive arc length at all. */
        val usable: Boolean
            get() = trackWidthM.isFinite() && trackWidthM > 0.0 &&
                drive.countsPerMetre().let { it.isFinite() && it > 0.0 }
    }

    /** Why an angle could not be turned into a plan. */
    enum class Refusal {
        /** The angle was NaN or infinite. */
        NON_FINITE_ANGLE,
        /** Zero degrees is not a motion; the firmware would reject an all-zero goal too. */
        ZERO_ANGLE,
        /** The track width or the distance calibration cannot produce a finite positive arc. */
        BAD_CALIBRATION,
        /** The resulting counts are below the firmware's non-zero floor. */
        TOO_SMALL_ANGLE,
        /** The resulting counts exceed the firmware's per-wheel ceiling. */
        TOO_LARGE_ANGLE,
        /** The requested counts-per-second rate is outside the firmware's accepted range. */
        BAD_RATE,
    }

    /** A planned in-place rotation, or a refusal. Never a claim that the angle was reached. */
    sealed class Plan {
        /**
         * @param move the exact four-wheel goal and rate that would be sent, in LF, LR, RF, RR order.
         * @param magnitudePerSide the unsigned per-side counts the angle produced, before the sign was
         *   applied. Exposed because the outer loop needs it to bound a correction.
         */
        data class Planned(val move: DistanceCounts.Plan.Move, val magnitudePerSide: Int) : Plan()
        data class Refused(val reason: Refusal) : Plan()
    }

    /**
     * Plan an in-place rotation of [angleDeg] degrees.
     *
     * Sign follows the frozen C4 convention: **positive is a left (counter-clockwise) turn**, matching
     * [dev.mibot.core.control.RobotAction.Turn]'s positive `angleRad` and the ESP-side
     * `LEFT -> [-L,-L,+R,+R]` vector.
     *
     * Both sides always receive the **same** magnitude, so this is a true in-place rotation and never a
     * pivot. A pivot (`turn(0, R, LEFT)`, an arc about the stationary side) is a different motion that
     * this conversion deliberately cannot produce.
     */
    fun plan(
        angleDeg: Double,
        countsPerSecond: Int = 400,
        calibration: TurnCalibration = TurnCalibration(),
    ): Plan {
        if (!angleDeg.isFinite()) return Plan.Refused(Refusal.NON_FINITE_ANGLE)
        if (angleDeg == 0.0) return Plan.Refused(Refusal.ZERO_ANGLE)
        if (!calibration.usable) return Plan.Refused(Refusal.BAD_CALIBRATION)

        val arcPerWheelM = abs(angleDeg) * PI / 180.0 * calibration.trackWidthM / 2.0
        val magnitude = (arcPerWheelM * calibration.drive.countsPerMetre()).roundToInt()
        // A non-zero angle that rounds to zero counts must not be reported as "you asked for zero
        // degrees": the caller did ask to turn, the request is simply below what the encoder can
        // express. Reporting ZERO_ANGLE here would hide that behind a message that blames the input.
        if (magnitude == 0) return Plan.Refused(Refusal.TOO_SMALL_ANGLE)
        val direction = if (angleDeg > 0) DistanceCounts.Direction.LEFT else DistanceCounts.Direction.RIGHT

        // Delegate the vector shape and the firmware bounds so they are checked in exactly one place.
        return when (val inner = DistanceCounts.turn(magnitude, magnitude, direction, countsPerSecond)) {
            is DistanceCounts.Plan.Move -> Plan.Planned(inner, magnitude)
            is DistanceCounts.Plan.Refused -> Plan.Refused(
                when (inner.reason) {
                    DistanceCounts.Reason.BAD_RATE -> Refusal.BAD_RATE
                    DistanceCounts.Reason.BELOW_FIRMWARE_FLOOR -> Refusal.TOO_SMALL_ANGLE
                    DistanceCounts.Reason.ABOVE_FIRMWARE_CEILING -> Refusal.TOO_LARGE_ANGLE
                    DistanceCounts.Reason.ZERO_TURN -> Refusal.ZERO_ANGLE
                    DistanceCounts.Reason.BAD_CALIBRATION -> Refusal.BAD_CALIBRATION
                    // Both magnitudes are non-negative by construction, and both are equal, so neither
                    // of these can be reached through this entry point.
                    DistanceCounts.Reason.NEGATIVE_MAGNITUDE,
                    DistanceCounts.Reason.ZERO_DISTANCE -> Refusal.BAD_CALIBRATION
                },
            )
        }
    }

    /**
     * Signed angular error that the outer loop still has to close, in degrees.
     *
     * Positive means "still needs more left turn". This is pure arithmetic on two readings; it does
     * **not** read the gyro, and it does **not** decide whether the reading is trustworthy.
     *
     * **Sign convention is not established here.** `measuredDeg` must already be expressed in the same
     * convention as `targetDeg` (positive = counter-clockwise yaw). A device whose yaw axis reports the
     * opposite sign must negate it at the sensor boundary; doing it here would hide the mismatch inside
     * a function that looks convention-neutral. That inversion is a device-verification item, not a
     * software one.
     *
     * The result is normalised into `-180..180` so a yaw that wrapped (or one reported unbounded) still
     * produces the short way round rather than a near-360 degree correction.
     */
    fun residualDegrees(targetDeg: Double, measuredDeg: Double): Double {
        if (!targetDeg.isFinite() || !measuredDeg.isFinite()) return Double.NaN
        var delta = (targetDeg - measuredDeg) % 360.0
        if (delta > 180.0) delta -= 360.0
        if (delta < -180.0) delta += 360.0
        return delta
    }

    /**
     * Whether a residual is small enough to leave alone, given gyro noise.
     *
     * Nominal only: [NOMINAL_DEADBAND_DEG] is a chosen starting value, not a measured noise floor. A
     * caller that treats this as "the turn is accurate" would be over-claiming — it means "stop
     * correcting", which is a different statement.
     */
    const val NOMINAL_DEADBAND_DEG = 0.5

    fun withinDeadband(residualDeg: Double, deadbandDeg: Double = NOMINAL_DEADBAND_DEG): Boolean {
        if (!residualDeg.isFinite() || !deadbandDeg.isFinite() || deadbandDeg < 0.0) return false
        return abs(residualDeg) <= deadbandDeg
    }
}
