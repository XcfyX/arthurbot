package dev.mibot.core.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Deterministic centimetre -> per-wheel encoder-count planning for the A1 "drive a fixed distance"
 * skill.
 *
 * This is a **software path only**. Nothing here is a hardware-qualified measurement: the
 * counts-per-revolution figure is a placeholder initial value and the wheel diameter is a candidate
 * parameter, so a plan produced here must never be presented as a verified physical distance. The
 * firmware still decides execution, the raw count goal is a relative encoder target (never metres),
 * and `COUNT_TARGET_HARDWARE_QUALIFIED` remains false.
 *
 * The output mirrors the firmware's raw relative-count goal (`firmware/motor-bench/motor_bench/
 * SpeedControl.h` `CountGoal`, accepted by `Safety.h` `MOVECOUNTS`): four signed per-wheel counts in
 * the fixed order LF, LR, RF, RR, where `delta[i] > 0` is that wheel's forward direction (the same
 * convention the closed-loop controller assumes when it faults `WRONG_DIRECTION`).
 */
object DistanceCounts {
    /** Nominal counts per output-shaft (wheel) revolution. Placeholder initial value, not a measurement. */
    const val NOMINAL_COUNTS_PER_REV = 2800.0

    /** Candidate wheel diameter in metres, matching the existing firmware candidate parameters. */
    const val NOMINAL_WHEEL_DIAMETER_M = 0.043

    // Firmware acceptance bounds, mirrored from `Safety.h` MOVECOUNTS validation and
    // `CountGoal::valid` so an impossible plan is refused locally instead of on the wire.
    const val MAX_ABS_DELTA = 20000
    /** A non-zero goal below 2 * CountGoal::tolerance is invalid in the firmware. */
    const val MIN_ABS_DELTA = 8
    /** Accepted commanded rate (counts/second), matching `CountGoal::valid`. */
    val CYCLE_RANGE = 25..2000

    /**
     * Conversion parameters. Both values are placeholders until a direction/distance calibration
     * exists, so the result is a *software* estimate only.
     */
    data class Calibration(
        val countsPerRev: Double = NOMINAL_COUNTS_PER_REV,
        val wheelDiameterM: Double = NOMINAL_WHEEL_DIAMETER_M,
    ) {
        /** Counts per metre of wheel travel under this calibration. */
        fun countsPerMetre(): Double = countsPerRev / (PI * wheelDiameterM)

        /**
         * Simple distance-correction entry point: keep the current shape but rescale it so that a run
         * commanded as [commandedCm] which physically travelled [measuredCm] would have been right.
         * Returns this calibration unchanged when either input makes a scale undefined.
         */
        fun corrected(commandedCm: Int, measuredCm: Int): Calibration {
            if (commandedCm == 0 || measuredCm == 0) return this
            return copy(countsPerRev = countsPerRev * (commandedCm.toDouble() / measuredCm.toDouble()))
        }
    }

    /** A planned goal or a local refusal; never a claim that the distance is physically reached. */
    sealed class Plan {
        /** Signed per-wheel counts in LF, LR, RF, RR order, plus the requested rate. */
        data class Move(val delta: List<Int>, val countsPerSecond: Int) : Plan()
        data class Refused(val reason: Reason) : Plan()
    }

    enum class Reason {
        ZERO_DISTANCE,
        ZERO_TURN,
        NEGATIVE_MAGNITUDE,
        BAD_CALIBRATION,
        BELOW_FIRMWARE_FLOOR,
        ABOVE_FIRMWARE_CEILING,
        BAD_RATE,
    }

    /** Which way an in-place rotation spins the body. */
    enum class Direction { LEFT, RIGHT }

    /**
     * Plan a straight run of [distanceCm] (> 0 forward, < 0 backward) as four equal-magnitude per-wheel
     * counts. Every wheel travels the same distance, so all four share one magnitude and sign.
     *
     * Two consequences of the firmware bounds are worth stating in plain terms, because they surface
     * as "the robot ignored my distance" in a UI: under the nominal calibration 1 cm is about 207
     * counts, and the firmware rejects a non-zero goal below 8 counts — so the smallest executable
     * distance is roughly **0.04 cm**, and anything smaller is refused as
     * [Reason.BELOW_FIRMWARE_FLOOR]. In the other direction the 20000-count ceiling caps a straight
     * run at roughly **96 cm** ([Reason.ABOVE_FIRMWARE_CEILING]).
     */
    fun straight(
        distanceCm: Int,
        countsPerSecond: Int = 400,
        calibration: Calibration = Calibration(),
    ): Plan {
        if (countsPerSecond !in CYCLE_RANGE) return Plan.Refused(Reason.BAD_RATE)
        val countsPerMetre = calibration.countsPerMetre()
        if (!countsPerMetre.isFinite() || countsPerMetre <= 0.0) return Plan.Refused(Reason.BAD_CALIBRATION)
        if (distanceCm == 0) return Plan.Refused(Reason.ZERO_DISTANCE)
        val magnitude = (abs(distanceCm) / 100.0 * countsPerMetre).roundToInt()
        if (magnitude < MIN_ABS_DELTA) return Plan.Refused(Reason.BELOW_FIRMWARE_FLOOR)
        if (magnitude > MAX_ABS_DELTA) return Plan.Refused(Reason.ABOVE_FIRMWARE_CEILING)
        val sign = if (distanceCm > 0) 1 else -1
        return Plan.Move(List(4) { sign * magnitude }, countsPerSecond)
    }

    /**
     * Plan an in-place rotation from the two per-side count **magnitudes**.
     *
     * The magnitudes must be non-negative and this function owns the sign: a LEFT (counter-clockwise)
     * turn drives the left wheels backwards and the right wheels forwards — `[-L, -L, +R, +R]` in
     * LF/LR/RF/RR order — and a RIGHT turn is that vector negated. Callers converting an angle must
     * therefore hand over *magnitudes plus a direction*, never pre-signed counts: signing here and
     * there would cancel out and spin the body the wrong way.
     *
     * The firmware needs no special case for this. Its own offline test already drives the four sign
     * patterns, including the two in-place ones, to `Completed`. One caveat worth knowing: an in-place
     * turn is the most demanding case for wheel-to-wheel synchronisation, because the skew check fails
     * after `high - low > 0.25` for 150 ms. A `TARGET_SKEW` result is therefore a **synchronisation
     * failure, not a malformed command** — do not surface it to the operator as a protocol error.
     *
     * Passing zero for one side is allowed, but it is **not** an in-place rotation: `turn(0, R, LEFT)`
     * leaves the left wheels stationary and drives the right ones forward, so the body pivots about the
     * stationary side and traces an arc of roughly half the track width. A true in-place rotation needs
     * **both** sides non-zero. Passing zero for both is refused, because the firmware rejects an
     * all-zero goal.
     */
    fun turn(
        leftCounts: Int,
        rightCounts: Int,
        direction: Direction,
        countsPerSecond: Int = 400,
    ): Plan {
        if (countsPerSecond !in CYCLE_RANGE) return Plan.Refused(Reason.BAD_RATE)
        if (leftCounts < 0 || rightCounts < 0) return Plan.Refused(Reason.NEGATIVE_MAGNITUDE)
        if (leftCounts == 0 && rightCounts == 0) return Plan.Refused(Reason.ZERO_TURN)
        for (magnitude in intArrayOf(leftCounts, rightCounts)) {
            if (magnitude == 0) continue
            if (magnitude < MIN_ABS_DELTA) return Plan.Refused(Reason.BELOW_FIRMWARE_FLOOR)
            if (magnitude > MAX_ABS_DELTA) return Plan.Refused(Reason.ABOVE_FIRMWARE_CEILING)
        }
        val leftSign = if (direction == Direction.LEFT) -1 else 1
        val rightSign = -leftSign
        return Plan.Move(
            listOf(leftSign * leftCounts, leftSign * leftCounts, rightSign * rightCounts, rightSign * rightCounts),
            countsPerSecond,
        )
    }
}
