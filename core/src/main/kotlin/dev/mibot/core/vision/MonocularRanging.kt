package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Calibrated monocular ranging for Mi 9 (Snapdragon 855, single RGB camera, no LiDAR/ToF).
 *
 * Two geometric methods are provided, both producing a [MetricDistance] with an explicit
 * uncertainty half-width:
 *  1. [groundContactRange]   – uses the bbox bottom edge (where the object meets the floor) plus
 *                              camera height / downward pitch / focal length (intrinsics).
 *  2. [knownHeightRange]     – similar triangles for an object of known real-world height.
 *
 * Both methods return [RangingOutcome.Unavailable] with a machine-readable [RangingFailure] and a
 * human reason when calibration is missing or the geometry is degenerate. They never emit a guessed
 * number of meters.
 *
 * WHEN THESE METHODS FAIL / ARE NOT TRUSTWORTHY (documented, not hand-waved):
 *  - Far range: as the contact point approaches the horizon the ray angle -> 0, so the distance
 *    estimate and its uncertainty blow up. Beyond [MAX_RANGE_M] we return OUT_OF_RANGE instead of a
 *    confident-looking number. Mi 9 monocular ground contact is only meaningful at short range.
 *  - Occlusion: if the object's bottom edge is hidden (a person behind a desk), the detected bottom
 *    is not the ground contact point and the range is wrong; nothing here can detect that.
 *  - Non-ground contact: an object that is carried, floating, on a step, or on sloped/uneven ground
 *    violates the flat-floor assumption; the result is silently wrong.
 *  - Camera roll / strong pitch change not in the calibration: the model assumes a level, known
 *    pitch; unmodeled roll breaks the vertical geometry.
 *  - Motion blur / rolling shutter during movement makes the bottom edge jitter.
 *  - Unknown object height: [knownHeightRange] needs a real height; a wrong height scales the range.
 *
 * Nothing here is a motion-safety credential. These are perception estimates; see DepthEstimation.kt.
 */

/** Machine-readable reason a ranging attempt failed. */
enum class RangingFailure {
    /** No usable intrinsics (null, or focal/height/principal point missing). */
    NO_CALIBRATION,

    /** Intrinsics or object parameters are present but physically nonsensical. */
    INVALID_GEOMETRY,

    /** The contact point is at/above the horizon, so the ray never meets the floor. */
    ABOVE_HORIZON,

    /** Computed distance (or projected size) is outside the reliable working range. */
    OUT_OF_RANGE,

    /** The projected extent collapsed to zero, so the relation is undefined. */
    DEGENERATE,
}

/** Which geometry produced a result. Mirrors [DistanceSource] but is specific to monocular methods. */
enum class RangingMethod { GROUND_CONTACT, KNOWN_HEIGHT }

/** Result of a single monocular ranging attempt. */
sealed interface RangingOutcome {
    data class Measured(val distance: MetricDistance, val method: RangingMethod) : RangingOutcome

    data class Unavailable(val failure: RangingFailure, val reason: String) : RangingOutcome

    /** Bridge to the shared depth contract; a Measured outcome becomes CALIBRATED. */
    fun asDepthEstimate(timestampMs: Long): DepthEstimate = when (this) {
        is Measured -> DepthEstimate.calibrated(distance)
        is Unavailable -> DepthEstimate.unavailable(timestampMs, "$failure: $reason")
    }
}

/**
 * Pinhole intrinsics plus the mount geometry needed for ground-contact ranging.
 *
 * All values must be finite (NaN/Inf are rejected at construction). Values may still be physically
 * nonsensical; [isUsable] gates that, and the ranging functions return UNAVAILABLE rather than throw,
 * so a partially-filled calibration degrades cleanly.
 *
 * @param focalLengthPx focal length in pixels for the working resolution (fx == fy assumed).
 * @param principalPointYPx vertical principal point in pixels.
 * @param cameraHeightM camera optical-center height above the floor.
 * @param pitchDownRad downward tilt of the optical axis (positive = looking down), radians.
 * @param heightUncertaintyM 1-sigma uncertainty of [cameraHeightM] (tape-measure / mount slop).
 * @param pitchUncertaintyRad 1-sigma uncertainty of [pitchDownRad] (IMU / protractor error).
 * @param bottomEdgeUncertaintyPx 1-sigma uncertainty of the detected bbox bottom edge, pixels.
 */
data class CameraIntrinsics(
    val focalLengthPx: Double,
    val imageWidthPx: Int,
    val imageHeightPx: Int,
    val principalPointXPx: Double,
    val principalPointYPx: Double,
    val cameraHeightM: Double,
    val pitchDownRad: Double,
    val heightUncertaintyM: Double = 0.02,
    val pitchUncertaintyRad: Double = 0.02,
    val bottomEdgeUncertaintyPx: Double = 2.0,
) {
    init {
        val finite = listOf(focalLengthPx, principalPointXPx, principalPointYPx, cameraHeightM, pitchDownRad,
            heightUncertaintyM, pitchUncertaintyRad, bottomEdgeUncertaintyPx)
        require(finite.all { it.isFinite() }) { "CameraIntrinsics values must be finite (no NaN/Inf)" }
    }

    /** True only when the parameters are physically usable for the geometric models. */
    fun isUsable(): Boolean = focalLengthPx > 0.0 && imageWidthPx > 0 && imageHeightPx > 0 &&
        cameraHeightM > 0.0 && heightUncertaintyM >= 0.0 && pitchUncertaintyRad >= 0.0 &&
        bottomEdgeUncertaintyPx >= 0.0 && pitchDownRad > -PI / 2 && pitchDownRad < PI / 2 &&
        principalPointYPx in 0.0..imageHeightPx.toDouble() &&
        principalPointXPx in 0.0..imageWidthPx.toDouble()
}

/** Reliable working range for Mi 9 monocular geometry; beyond this the estimate is not trusted. */
const val MAX_RANGE_M: Double = 12.0

/** Below this the object is either touching the lens or the contact point is unreliable. */
const val MIN_RANGE_M: Double = 0.15

/** Below this projected height (pixels) the similar-triangle relation is too noisy. */
const val MIN_PROJECTED_HEIGHT_PX: Double = 4.0

/** Ray angle below the horizon (radians) closer than this counts as "no floor intersection". */
private const val MIN_BELOW_HORIZON_RAD = 1e-3

private fun invalidGeometry(reason: String) = RangingOutcome.Unavailable(RangingFailure.INVALID_GEOMETRY, reason)
private fun noCalibration(reason: String) = RangingOutcome.Unavailable(RangingFailure.NO_CALIBRATION, reason)

/** Fit only the vertical optical centre from one measured floor contact; verify at another range. */
fun groundContactPrincipalPointY(bottomFraction: Double, actualM: Double,
    intrinsics: CameraIntrinsics): Double? {
    if (!intrinsics.isUsable() || !actualM.isFinite() || actualM !in .20..2.0 ||
        // A downward-facing camera sees distant floor contacts above image centre.
        !bottomFraction.isFinite() || bottomFraction !in .035..0.965) return null
    val rayAngle = atan(intrinsics.cameraHeightM / actualM) - intrinsics.pitchDownRad
    if (rayAngle !in -1.2..1.2) return null
    val cy = bottomFraction * intrinsics.imageHeightPx - intrinsics.focalLengthPx * tan(rayAngle)
    return cy.takeIf { it.isFinite() && it in
        intrinsics.imageHeightPx * .4..intrinsics.imageHeightPx * .6 }
}

/**
 * Ground-contact ranging: the object's bbox bottom edge is assumed to be where it touches a flat
 * floor. The angle of that pixel below the horizon is `pitchDown + atan((yPx - cy) / f)`, and the
 * ground distance is `h / tan(angle)`.
 *
 * @param box normalized image box; [BoundingBox.bottom] is the contact edge (0 top .. 1 bottom).
 * @param intrinsics calibration; `null` or unusable -> UNAVAILABLE(NO_CALIBRATION).
 * @param confidence caller's confidence that this box is a valid ground-contacting object in [0,1].
 */
fun groundContactRange(
    box: BoundingBox,
    intrinsics: CameraIntrinsics?,
    timestampMs: Long,
    confidence: Double = 0.5,
    maxRangeM: Double = MAX_RANGE_M,
    minRangeM: Double = MIN_RANGE_M,
): RangingOutcome {
    if (intrinsics == null || intrinsics.focalLengthPx <= 0.0 || intrinsics.imageHeightPx <= 0) {
        return noCalibration("missing or unusable focal length / image height")
    }
    if (!intrinsics.isUsable()) return invalidGeometry("intrinsics present but not physically usable")
    require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1] (got $confidence)" }
    require(maxRangeM.isFinite() && maxRangeM > minRangeM && minRangeM > 0.0) { "invalid range bounds" }

    val yPx = box.bottom * intrinsics.imageHeightPx
    val belowAxis = atan((yPx - intrinsics.principalPointYPx) / intrinsics.focalLengthPx)
    val belowHorizon = intrinsics.pitchDownRad + belowAxis
    if (belowHorizon <= MIN_BELOW_HORIZON_RAD) {
        return RangingOutcome.Unavailable(RangingFailure.ABOVE_HORIZON,
            "contact point at/above horizon (belowHorizon=${belowHorizon}rad); no floor intersection")
    }
    val meters = intrinsics.cameraHeightM / tan(belowHorizon)
    if (!meters.isFinite()) return invalidGeometry("distance not finite")
    if (meters > maxRangeM) {
        return RangingOutcome.Unavailable(RangingFailure.OUT_OF_RANGE, "distance ${meters}m exceeds max ${maxRangeM}m")
    }
    if (meters < minRangeM) {
        return RangingOutcome.Unavailable(RangingFailure.OUT_OF_RANGE, "distance ${meters}m below min ${minRangeM}m")
    }

    // 1-sigma propagation: d = h / tan(a), a = pitch + atan((y-cy)/f)
    val sinA = sin(belowHorizon)
    val ddDa = intrinsics.cameraHeightM / (sinA * sinA)            // |dd/da|
    val daDy = intrinsics.focalLengthPx /
        (intrinsics.focalLengthPx * intrinsics.focalLengthPx +
            (yPx - intrinsics.principalPointYPx) * (yPx - intrinsics.principalPointYPx))
    val sigmaA = sqrt(intrinsics.pitchUncertaintyRad * intrinsics.pitchUncertaintyRad +
        (daDy * intrinsics.bottomEdgeUncertaintyPx) * (daDy * intrinsics.bottomEdgeUncertaintyPx))
    val ddDh = 1.0 / tan(belowHorizon)                              // |dd/dh|
    val sigmaD = sqrt((ddDh * intrinsics.heightUncertaintyM) * (ddDh * intrinsics.heightUncertaintyM) +
        (ddDa * sigmaA) * (ddDa * sigmaA))

    return RangingOutcome.Measured(
        MetricDistance(meters, sigmaD, DistanceSource.MONOCULAR_GROUND_CONTACT, timestampMs, confidence),
        RangingMethod.GROUND_CONTACT,
    )
}

/**
 * Known-height ranging via similar triangles: an object of real height H projecting to `hPx` pixels
 * sits at `Z = f * H / hPx`. Requires the object's full height to be visible and its real height to
 * be known (e.g. an average adult ~1.7 m). A wrong H scales the answer proportionally.
 *
 * @param realHeightM known real-world height of the object in meters (> 0).
 * @param realHeightUncertaintyM 1-sigma uncertainty of [realHeightM].
 */
fun knownHeightRange(
    box: BoundingBox,
    realHeightM: Double,
    realHeightUncertaintyM: Double,
    intrinsics: CameraIntrinsics?,
    timestampMs: Long,
    confidence: Double = 0.5,
    maxRangeM: Double = MAX_RANGE_M,
): RangingOutcome {
    if (intrinsics == null || intrinsics.focalLengthPx <= 0.0 || intrinsics.imageHeightPx <= 0) {
        return noCalibration("missing or unusable focal length / image height")
    }
    if (!intrinsics.isUsable()) return invalidGeometry("intrinsics present but not physically usable")
    if (!realHeightM.isFinite() || realHeightM <= 0.0) return invalidGeometry("realHeightM must be finite and > 0")
    if (!realHeightUncertaintyM.isFinite() || realHeightUncertaintyM < 0.0) {
        return invalidGeometry("realHeightUncertaintyM must be finite and >= 0")
    }
    require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1] (got $confidence)" }
    require(maxRangeM.isFinite() && maxRangeM > 0.0) { "maxRangeM must be > 0" }

    val hPx = (box.bottom - box.top) * intrinsics.imageHeightPx
    if (hPx <= 0.0) return RangingOutcome.Unavailable(RangingFailure.DEGENERATE, "projected height is zero")
    if (hPx < MIN_PROJECTED_HEIGHT_PX) {
        return RangingOutcome.Unavailable(RangingFailure.OUT_OF_RANGE,
            "projected height ${hPx}px below ${MIN_PROJECTED_HEIGHT_PX}px; too far / too small to range")
    }
    val meters = intrinsics.focalLengthPx * realHeightM / hPx
    if (!meters.isFinite()) return invalidGeometry("distance not finite")
    if (meters > maxRangeM) {
        return RangingOutcome.Unavailable(RangingFailure.OUT_OF_RANGE, "distance ${meters}m exceeds max ${maxRangeM}m")
    }

    val relH = realHeightUncertaintyM / realHeightM
    val relPx = intrinsics.bottomEdgeUncertaintyPx / hPx
    val sigmaD = meters * sqrt(relH * relH + relPx * relPx)

    return RangingOutcome.Measured(
        MetricDistance(meters, sigmaD, DistanceSource.MONOCULAR_KNOWN_HEIGHT, timestampMs, confidence),
        RangingMethod.KNOWN_HEIGHT,
    )
}
