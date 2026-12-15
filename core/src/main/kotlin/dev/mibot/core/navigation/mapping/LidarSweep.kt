package dev.mibot.core.navigation.mapping

import kotlin.math.PI
import kotlin.math.abs

/**
 * One FM1828 revolution reduced to the 90 bins the firmware actually samples
 * (`points` in `/api/lidar`): four degrees per bin, first bin centred at +2°.
 *
 * Bearing convention (documented in docs/contracts/system-contract.md §9):
 * 0° is the chassis +X forward axis, positive is counter-clockwise towards +Y
 * (left), so bin [i] is `2° + 4° * i` and the 90 bins wrap the full circle.
 * The firmware's rotation direction was never measured; this convention is a
 * contract assumption, not a verified fact.
 *
 * `rangesM` entries are metres; NaN means "no returning echo / missing
 * sector" and must stay unknown — never zero distance, never free space.
 * `rangesM == null` means the frame carries health metadata only (the compact
 * `lidar` object of the WS telemetry frame never carries the 90 points).
 *
 * `ageMs` is the firmware's own measure of how old this revolution already was
 * when it was reported. [LIDAR_AGE_UNKNOWN_MS] (negative) means the document
 * carried no age at all: that is an unknown age, not a fresh frame, and the
 * sweep gate must refuse it (fail-closed).
 */
data class LidarSweep(
    val sweepAtMs: Long,
    val receivedAtMs: Long,
    /** Firmware boot id; null when the frame shape does not carry it (telemetry summary). */
    val boot: Long?,
    /** Firmware odometry origin id; null when absent. */
    val originId: Long?,
    val session: Long,
    val epoch: Long,
    val health: String,
    val fresh: Boolean,
    val enabled: Boolean,
    val coveragePct: Int,
    val ageMs: Long,
    val revolutions: Long,
    val rangesM: DoubleArray?,
    val rejectedPoints: Int = 0,
    /**
     * Arrival time of the first accepted sector frame of this revolution, on the
     * device clock. Null on firmware that predates the per-sector timing fields.
     */
    val sweepStartAtMs: Long? = null,
    /**
     * 90 sector offsets relative to [sweepStartAtMs]; `-1` means that sector had no
     * valid frame this revolution. Null when absent, malformed or not 90 items —
     * a partial list cannot reconstruct the true coverage and is discarded whole.
     */
    val sectorDtMs: List<Int>? = null,
    /**
     * The odometry pose the firmware recorded for *this* revolution, in the
     * `ODOM_LOCAL_RESET` frame. It is not "the latest /api/odom": using the live
     * pose for an 800 ms-old revolution is exactly the skew this field removes.
     */
    val pairedPose: Pose2D? = null,
    /** Origin id that [pairedPose] was recorded under, for epoch matching. */
    val pairedPoseOriginId: Long? = null,
    /** Body linear speed during this revolution, metres per second; null when unreported. */
    val pairedPoseLinearMps: Double? = null,
    /** Body angular rate during this revolution, degrees per second; null when unreported. */
    val pairedPoseAngularDps: Double? = null,
) {
    val hasRanges: Boolean get() = rangesM != null
    val binCount: Int get() = rangesM?.size ?: 0

    /** The frame carried a same-revolution pose, so the sweep gate may skip the live-pose skew test. */
    val hasPairedPose: Boolean get() = pairedPose != null

    /** The frame stated its age; a missing age must never be read as "0 ms, fresh". */
    val hasAge: Boolean get() = ageMs >= 0L

    /** Bins with a real echo in the plausible range; the mapping gate needs a real subset. */
    val validBins: Int
        get() = rangesM?.count { it.isFinite() && it > 0.0 } ?: 0

    fun bearingDeg(bin: Int): Double = LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin

    fun bearingRad(bin: Int): Double = bearingDeg(bin) * DEG_TO_RAD

    fun rangeM(bin: Int): Double = rangesM?.getOrNull(bin) ?: Double.NaN

    /** Range clamped to the sensor's documented ceiling; NaN stays NaN. */
    fun clampedRangeM(bin: Int, maxRangeM: Double = LIDAR_MAX_RANGE_M): Double {
        val range = rangeM(bin)
        if (!range.isFinite() || range <= 0.0) return Double.NaN
        return if (range > maxRangeM) maxRangeM else range
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LidarSweep) return false
        return sweepAtMs == other.sweepAtMs && receivedAtMs == other.receivedAtMs &&
            boot == other.boot && originId == other.originId && session == other.session &&
            epoch == other.epoch && health == other.health && fresh == other.fresh &&
            enabled == other.enabled && coveragePct == other.coveragePct &&
            ageMs == other.ageMs && revolutions == other.revolutions &&
            rejectedPoints == other.rejectedPoints && rangesM.contentEquals(other.rangesM) &&
            sweepStartAtMs == other.sweepStartAtMs && sectorDtMs == other.sectorDtMs &&
            pairedPose == other.pairedPose && pairedPoseOriginId == other.pairedPoseOriginId &&
            pairedPoseLinearMps == other.pairedPoseLinearMps &&
            pairedPoseAngularDps == other.pairedPoseAngularDps
    }

    override fun hashCode(): Int {
        var result = sweepAtMs.hashCode()
        result = 31 * result + receivedAtMs.hashCode()
        result = 31 * result + boot.hashCode()
        result = 31 * result + originId.hashCode()
        result = 31 * result + session.hashCode()
        result = 31 * result + epoch.hashCode()
        result = 31 * result + health.hashCode()
        result = 31 * result + fresh.hashCode()
        result = 31 * result + enabled.hashCode()
        result = 31 * result + coveragePct
        result = 31 * result + ageMs.hashCode()
        result = 31 * result + revolutions.hashCode()
        result = 31 * result + rejectedPoints
        result = 31 * result + (rangesM?.contentHashCode() ?: 0)
        result = 31 * result + (sweepStartAtMs?.hashCode() ?: 0)
        result = 31 * result + (sectorDtMs?.hashCode() ?: 0)
        result = 31 * result + (pairedPose?.hashCode() ?: 0)
        result = 31 * result + (pairedPoseOriginId?.hashCode() ?: 0)
        result = 31 * result + (pairedPoseLinearMps?.hashCode() ?: 0)
        result = 31 * result + (pairedPoseAngularDps?.hashCode() ?: 0)
        return result
    }
}

const val LIDAR_BIN_COUNT = 90
const val LIDAR_BIN_STEP_DEG = 4.0
const val LIDAR_FIRST_BIN_DEG = 2.0

/**
 * Mapping range cap in metres: how far one echo is allowed to write evidence into
 * the grid. It is a rendering/mapping decision, not a hardware limit — see
 * [LIDAR_ABS_MAX_RANGE_M] for the parse-time plausibility ceiling.
 */
const val LIDAR_MAX_RANGE_M = 3.5

/**
 * Parse-time plausibility ceiling in metres. An echo beyond this is malformed
 * (or a unit error) and counts as a rejected point; an echo between
 * [LIDAR_MAX_RANGE_M] and this value is a *legal* measurement that the mapping
 * layer simply truncates, so it must never be counted as a rejected point — a
 * single real wall 4 m away would otherwise mark the whole revolution degraded.
 */
const val LIDAR_ABS_MAX_RANGE_M = 12.0

/** Sentinels for "the document did not say": never a valid age, never fresh. */
const val LIDAR_AGE_UNKNOWN_MS = -1L

private val DEG_TO_RAD = PI / 180.0

/** Maps a reported angle in [0,360) to the 90-bin index, or null when off-grid. */
internal fun lidarBinForAngleDeg(angleDeg: Double, toleranceDeg: Double = 0.26): Int? {
    if (!angleDeg.isFinite() || angleDeg < 0.0 || angleDeg >= 360.0) return null
    val raw = (angleDeg - LIDAR_FIRST_BIN_DEG) / LIDAR_BIN_STEP_DEG
    val bin = Math.rint(raw).toInt()
    if (bin < 0 || bin >= LIDAR_BIN_COUNT) return null
    if (abs(raw - bin.toDouble()) > toleranceDeg / LIDAR_BIN_STEP_DEG) return null
    return bin
}
