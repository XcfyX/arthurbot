package dev.mibot.core.vision

import dev.mibot.core.state.DetectedObject
import kotlin.math.atan
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Pixel-level floor-depth evidence, not missing-object inference. */
data class FloorRayEvidence(
    val bearingRad: Double,
    val nearestM: Double,
    val farthestM: Double,
    val confidence: Double,
    val observedAtMs: Long,
    val originLeftM: Double = 0.0,
)

/**
 * Conservative monocular floor consistency check: the observed inverse-depth
 * profile must actually follow a calibrated flat-floor perspective profile.
 * Otherwise no FREE result is produced. A single candidate is diagnostic only;
 * the live map integrator requires a second consecutive observation.
 *
 * Not a substitute for segmentation/ToF on cables or drop-offs; first real-world
 * validation must explicitly check these and keep UNKNOWN where unresolved.
 */
object DepthFloorRayEstimator {
    fun estimate(
        disparity: FloatArray,
        width: Int,
        height: Int,
        intrinsics: CameraIntrinsics?,
        objects: List<DetectedObject>,
        capturedAtMs: Long,
    ): List<FloorRayEvidence> {
        if (capturedAtMs < 0 || disparity.size != width * height) return emptyList()
        val s = intrinsics?.scaledTo(width, height) ?: return emptyList()
        val rows = FloorPerspective.fitRows(s, height)

        val results = ArrayList<FloorRayEvidence>()
        for (fractionX in FloorPerspective.COLUMN_FRACTIONS) {
            val x = (fractionX * (width - 1)).toInt()
            if (FloorPerspective.blockedByDetection(fractionX, objects)) continue
            val fit = fitFloorColumn(disparity, width, height, x, s, rows) ?: continue
            var nearest = fit.nearestM
            // A downward mount sees ground nearer than the .14m fitting band.
            // Extend only across contiguous pixels that still match the fitted
            // floor; a mismatch, missing pixel or image edge ends the evidence.
            val firstRow = FloorPerspective.rowForGroundRange(nearest, s, height)
            if (firstRow != null) for (y in firstRow + 1 until height) {
                val range = FloorPerspective.rowGroundRange(y, s) ?: break
                if (range < .10) break
                val measured = FloorPerspective.inverseDepthAt(disparity, width, x, y) ?: break
                val predicted = fit.predicted(1.0 / range)
                if (predicted <= 0.0 || abs(measured - predicted) > .08 * abs(predicted)) break
                nearest = range
            }
            // A vertical image column intersects the ground along an offset
            // line when pitched down: left = pixelSlope * (forward*cos(pitch)
            // + height*sin(pitch)). Its range is along that ground line.
            val pixelSlope = (s.cx - x) / s.fx
            val bearing = atan(pixelSlope * cos(s.pitchDownRad))
            results += FloorRayEvidence(
                bearingRad = bearing,
                nearestM = nearest / cos(bearing),
                farthestM = fit.farthestM / cos(bearing),
                confidence = (.45 + .35 * (fit.r2 - FloorPerspective.MIN_FIT_R2) /
                    (1.0 - FloorPerspective.MIN_FIT_R2)).coerceIn(.45, .8),
                observedAtMs = capturedAtMs,
                originLeftM = pixelSlope * s.cameraHeightM * sin(s.pitchDownRad),
            )
        }
        return results
    }
}
