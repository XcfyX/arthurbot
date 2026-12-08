package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * One encoder + IMU sample. Wheel order is the firmware's `counts[4]`:
 * **LF, LR, RF, RR**, forward positive after the firmware's polarity correction,
 * cumulative since boot (never a delta).
 *
 * [imuHeadingRad] is the chassis heading relative to the odometry origin in the
 * `Pose2D` convention (CCW positive). When it is present and sane the heading
 * increment comes from the gyro; otherwise the left/right wheel difference is
 * used. This class is a *relative* dead-reckoning estimate: it is not a
 * compass, not absolute, and the wheel geometry defaults are placeholders
 * (see docs/contracts/system-contract.md §9).
 */
data class OdometrySample(
    val counts: IntArray,
    val atMs: Long,
    val imuHeadingRad: Double? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is OdometrySample && atMs == other.atMs &&
            imuHeadingRad == other.imuHeadingRad && counts.contentEquals(other.counts))

    override fun hashCode(): Int =
        31 * counts.contentHashCode() + atMs.hashCode() + (imuHeadingRad?.hashCode() ?: 0)
}

enum class OdometrySource { IMU, ENCODER, IMU_FALLBACK_ENCODER }

enum class OdometryRejectReason {
    TIMESTAMP_NOT_MONOTONIC,
    SAMPLE_GAP,
    BAD_WHEEL_COUNT,
    BAD_IMU_HEADING,
}

data class OdometryUpdate(
    val accepted: Boolean,
    val rejectReason: OdometryRejectReason?,
    val pose: Pose2D,
    val deltaDistanceM: Double,
    val deltaYawRad: Double,
    val source: OdometrySource?,
    val atMs: Long,
)

/**
 * Differential-drive dead reckoning for the mapper.
 *
 * Translation comes from the four encoders (left = LF+LR, right = RF+RR),
 * heading from the IMU increment when available. Midpoint integration keeps
 * short arcs from folding the position estimate.
 *
 * A gap longer than [maxGapMs] (250 ms, the firmware's own sample-gap limit)
 * is refused and re-baselined: no motion is invented across a missing sample
 * window.
 */
class DeadReckoningOdometry(
    val countsPerMeter: Double = DEFAULT_COUNTS_PER_METER,
    val trackWidthM: Double = DEFAULT_TRACK_WIDTH_M,
    val maxGapMs: Long = DEFAULT_MAX_GAP_MS,
    val maxImuStepRad: Double = DEFAULT_MAX_IMU_STEP_RAD,
    initialPose: Pose2D = Pose2D.IDENTITY,
) {
    init {
        require(countsPerMeter.isFinite() && countsPerMeter > 0.0) { "countsPerMeter must be > 0" }
        require(trackWidthM.isFinite() && trackWidthM > 0.0) { "trackWidthM must be > 0" }
        require(maxGapMs >= 0) { "maxGapMs must be >= 0" }
    }

    var pose: Pose2D = initialPose
        private set

    var lastAtMs: Long? = null
        private set

    var pathLengthM: Double = 0.0
        private set

    var lastSource: OdometrySource? = null
        private set

    private var lastLeftM: Double? = null
    private var lastRightM: Double? = null
    private var lastImuHeadingRad: Double? = null

    fun reset(pose: Pose2D = Pose2D.IDENTITY) {
        this.pose = pose
        lastAtMs = null
        pathLengthM = 0.0
        lastSource = null
        lastLeftM = null
        lastRightM = null
        lastImuHeadingRad = null
    }

    fun update(sample: OdometrySample): OdometryUpdate {
        if (sample.counts.size != 4) {
            return reject(sample, OdometryRejectReason.BAD_WHEEL_COUNT)
        }
        val imu = sample.imuHeadingRad
        if (imu != null && !imu.isFinite()) {
            return reject(sample, OdometryRejectReason.BAD_IMU_HEADING)
        }

        val leftM = (sample.counts[0].toDouble() + sample.counts[1].toDouble()) / 2.0 / countsPerMeter
        val rightM = (sample.counts[2].toDouble() + sample.counts[3].toDouble()) / 2.0 / countsPerMeter

        val previousAt = lastAtMs
        if (previousAt == null) {
            baseline(sample, leftM, rightM, imu)
            return OdometryUpdate(true, null, pose, 0.0, 0.0, null, sample.atMs)
        }

        if (sample.atMs <= previousAt) {
            return reject(sample, OdometryRejectReason.TIMESTAMP_NOT_MONOTONIC)
        }
        if (sample.atMs - previousAt > maxGapMs) {
            // Re-baseline without integrating the unknown interval.
            baseline(sample, leftM, rightM, imu)
            return OdometryUpdate(false, OdometryRejectReason.SAMPLE_GAP, pose, 0.0, 0.0, null, sample.atMs)
        }

        val dLeft = leftM - (lastLeftM ?: leftM)
        val dRight = rightM - (lastRightM ?: rightM)
        val distance = (dLeft + dRight) / 2.0
        var dYaw = (dRight - dLeft) / trackWidthM
        var source = OdometrySource.ENCODER

        if (imu != null) {
            val previousImu = lastImuHeadingRad
            if (previousImu != null) {
                val imuDelta = PoseMath.angleDelta(previousImu, imu)
                if (abs(imuDelta) <= maxImuStepRad) {
                    dYaw = imuDelta
                    source = OdometrySource.IMU
                } else {
                    source = OdometrySource.IMU_FALLBACK_ENCODER
                }
            }
        }

        val midYaw = pose.yawRad + dYaw / 2.0
        val nextPose = Pose2D(
            xM = pose.xM + distance * cos(midYaw),
            yM = pose.yM + distance * sin(midYaw),
            yawRad = PoseMath.normalizeAngle(pose.yawRad + dYaw),
        )
        pose = nextPose
        lastAtMs = sample.atMs
        lastLeftM = leftM
        lastRightM = rightM
        lastImuHeadingRad = imu
        lastSource = source
        pathLengthM += abs(distance)
        return OdometryUpdate(true, null, nextPose, distance, dYaw, source, sample.atMs)
    }

    /**
     * Adopts an externally computed pose as the authoritative estimate instead of
     * integrating encoders: an outside fusion or scan-match result wins, the grid
     * keeps placing sweeps against it.
     *
     * Only the travelled chord between the previous pose and [externalPose] is
     * added to [pathLengthM], and only when the clock continues — a re-baselined
     * pose ([resetClock]) is a new origin, not distance driven. Encoder baselines
     * are dropped so the next [update] re-baselines instead of deriving motion
     * from counts sampled in a different frame.
     */
    fun syncExternalPose(
        externalPose: Pose2D,
        atMs: Long,
        resetClock: Boolean = false,
    ): OdometryUpdate {
        if (!externalPose.isFinite) {
            return OdometryUpdate(
                accepted = false,
                rejectReason = OdometryRejectReason.BAD_IMU_HEADING,
                pose = pose,
                deltaDistanceM = 0.0,
                deltaYawRad = 0.0,
                source = null,
                atMs = atMs,
            )
        }
        val previousAt = lastAtMs
        if (!resetClock && previousAt != null && atMs < previousAt) {
            return OdometryUpdate(
                accepted = false,
                rejectReason = OdometryRejectReason.TIMESTAMP_NOT_MONOTONIC,
                pose = pose,
                deltaDistanceM = 0.0,
                deltaYawRad = 0.0,
                source = null,
                atMs = atMs,
            )
        }

        val previousPose = pose
        val dYaw = PoseMath.angleDelta(previousPose.yawRad, externalPose.yawRad)
        val dx = externalPose.xM - previousPose.xM
        val dy = externalPose.yM - previousPose.yM
        val midYaw = previousPose.yawRad + dYaw / 2.0
        val signedDistance = dx * cos(midYaw) + dy * sin(midYaw)

        pose = externalPose
        lastAtMs = atMs
        lastLeftM = null
        lastRightM = null
        lastImuHeadingRad = externalPose.yawRad
        lastSource = OdometrySource.IMU
        if (!resetClock && previousAt != null) pathLengthM += abs(signedDistance)
        return OdometryUpdate(
            accepted = true,
            rejectReason = null,
            pose = pose,
            deltaDistanceM = signedDistance,
            deltaYawRad = dYaw,
            source = OdometrySource.IMU,
            atMs = atMs,
        )
    }

    private fun baseline(sample: OdometrySample, leftM: Double, rightM: Double, imuHeadingRad: Double?) {
        lastAtMs = sample.atMs
        lastLeftM = leftM
        lastRightM = rightM
        lastImuHeadingRad = imuHeadingRad
        lastSource = null
    }

    private fun reject(sample: OdometrySample, reason: OdometryRejectReason): OdometryUpdate =
        OdometryUpdate(false, reason, pose, 0.0, 0.0, null, sample.atMs)

    companion object {
        /** 19.7104 counts/mm = the firmware distance scale actually used by motion commands. */
        const val DEFAULT_COUNTS_PER_METER = 19710.4

        /** 146 mm — placeholder, never an independent measurement. */
        const val DEFAULT_TRACK_WIDTH_M = 0.146

        /** The firmware refuses a >250 ms encoder gap; this layer re-baselines instead. */
        const val DEFAULT_MAX_GAP_MS = 250L

        /** A single >120° gyro step in one interval is treated as a jump, not motion. */
        val DEFAULT_MAX_IMU_STEP_RAD = Math.toRadians(120.0)
    }
}
