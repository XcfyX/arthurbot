package dev.mibot.core.vision

import dev.mibot.core.state.DetectedObject
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Calibrated flat-floor perspective shared by FREE evidence and ground-occlusion
 * evidence, so both judge the same floor profile instead of two different ones.
 *
 * The camera geometry turns an image row into a ground range without any depth
 * value: range = cameraHeight / tan(pitch + rowAngle). Only the model's *relative*
 * inverse depth is then needed, and only within a single frame, which is exactly
 * what a relative depth model actually supports.
 */
internal data class ScaledIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val cameraHeightM: Double,
    val pitchDownRad: Double,
)

/**
 * CameraX crop is handled by calibration. The 256x256 MiDaS tensor is resized
 * independently in X/Y, so its fx and fy must scale separately.
 */
internal fun CameraIntrinsics.scaledTo(width: Int, height: Int): ScaledIntrinsics? {
    if (!isUsable() || width < 32 || height < 32) return null
    val fx = focalLengthPx * width / imageWidthPx
    val fy = focalLengthPx * height / imageHeightPx
    if (fx <= 0 || fy <= 0) return null
    return ScaledIntrinsics(fx, fy,
        principalPointXPx * width / imageWidthPx,
        principalPointYPx * height / imageHeightPx,
        cameraHeightM, pitchDownRad)
}

/** A column whose observed inverse-depth profile actually follows a flat floor. */
internal data class FloorColumnFit(
    val x: Int,
    val slope: Double,
    val intercept: Double,
    val r2: Double,
    val nearestM: Double,
    val farthestM: Double,
    /** inverseGround (1/m) to observed inverse depth, for the accepted rows only. */
    val samples: List<Pair<Double, Double>>,
) {
    fun predicted(inverseGround: Double): Double = intercept + slope * inverseGround
}

internal object FloorPerspective {
    /** Rows nearer than this are under the body or inside the lens' near field. */
    const val NEAR_M = .14
    const val FAR_M = 1.45

    /** Ground ranges sampled to fit the floor profile; deliberately not fixed image rows. */
    val FIT_RANGES_M = listOf(.14, .20, .28, .40, .60, .90, 1.40)

    /** A column is only floor evidence when its profile really follows the floor. */
    /**
     * How well one column's five samples must fit the floor line.
     *
     * 0.93 rejected whole sectors of perfectly walkable floor: the samples come from MiDaS,
     * whose noise on a tiled floor easily costs that much on a five-point fit, and a
     * rejected column produces no free-space ray at all. A field run showed rays covering
     * only -0.54..+0.12 rad while the left half of the frame was open floor, which starved
     * the planner of exactly the space it needed to route around an obstacle. 0.85 matches
     * the pooled-profile acceptance so the two agree on what counts as floor.
     */
    const val MIN_FIT_R2 = .85

    /**
     * Limited sector coverage: neighbouring sectors are NOT implicitly free.
     *
     * 13 columns at 0.06 spacing was the ceiling on free-space evidence, because one
     * column yields at most one ray. At 1 m that spans only ~78 cm, i.e. about 8 grid
     * cells, so the planner never had lateral evidence wide enough to route around
     * anything — even with open floor on both sides it reported NO_VERIFIED_FREE_CORRIDOR.
     * 25 columns at 0.03 roughly doubles the lateral resolution for twice the fit cost.
     */
    val COLUMN_FRACTIONS: List<Double> = (0..24).map { .14 + it * .03 }

    fun groundRangeAtRow(y: Int, s: ScaledIntrinsics): Double? =
        rowGroundRange(y, s)?.takeIf { it in NEAR_M..FAR_M }

    /**
     * Ground range implied by a row, with no far cap. Occlusion scanning needs rows
     * beyond [FAR_M]: an object at 1.1 m only shows as "nearer than the floor" on rows
     * whose floor range is clearly larger than 1.1 m. [NEAR_M]..[FAR_M] stays the
     * trusted band for *fitting* the profile; this is only used to evaluate it.
     */
    fun rowGroundRange(y: Int, s: ScaledIntrinsics): Double? {
        val below = s.pitchDownRad + atan((y - s.cy) / s.fy)
        if (below <= .01) return null
        val range = s.cameraHeightM / tan(below)
        return range.takeIf { it.isFinite() && it > 0.0 }
    }

    fun rowForGroundRange(range: Double, s: ScaledIntrinsics, height: Int): Int? {
        if (!range.isFinite() || range <= 0.0) return null
        val y = (s.cy + s.fy * tan(atan(s.cameraHeightM / range) - s.pitchDownRad)).roundToInt()
        return y.takeIf { it in 0 until height }
    }

    /**
     * Rows that sample real ground ranges. With a 4.5 cm camera most lower image
     * rows are closer than the near field and cannot supply five usable points.
     */
    fun fitRows(s: ScaledIntrinsics, height: Int): List<Int> =
        FIT_RANGES_M.mapNotNull { rowForGroundRange(it, s, height) }.distinct()

    /** Median of five horizontal depth pixels; one bad pixel cannot move the sample. */
    fun inverseDepthAt(disparity: FloatArray, width: Int, x: Int, y: Int): Double? {
        val values = (-2..2).mapNotNull { off ->
            disparity[y * width + (x + off).coerceIn(0, width - 1)].toDouble()
                .takeIf { it.isFinite() && it > 0.0 }
        }.sorted()
        return if (values.size < 4) null else values[values.size / 2]
    }

    /** An observed 2D object at this bearing makes the floor there unknown, not measured. */
    fun blockedByDetection(fractionX: Double, objects: List<DetectedObject>): Boolean =
        objects.any { o ->
            val box = o.boundingBox
            o.confidence >= .40 && fractionX in (box.left - .025)..(box.right + .025) &&
                box.bottom >= .53 && box.top <= .95
        }
}

/**
 * Fits one column's inverse-depth against the calibrated ground profile.
 *
 * A slope <= 0 means the column does not get nearer towards the bottom of the
 * image, and a low R2 means it does not follow a flat floor at all (an obstacle,
 * a wall, a tilted camera). Both are rejected: a floor claim needs the floor.
 */
internal fun fitFloorColumn(
    disparity: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    s: ScaledIntrinsics,
    rows: List<Int>,
): FloorColumnFit? {
    val measured = ArrayList<Pair<Double, Double>>(rows.size)
    for (y in rows) {
        val range = FloorPerspective.groundRangeAtRow(y, s) ?: continue
        val value = FloorPerspective.inverseDepthAt(disparity, width, x, y) ?: continue
        measured += (1.0 / range) to value
    }
    if (measured.size < 5) return null
    val gMean = measured.sumOf { it.first } / measured.size
    val vMean = measured.sumOf { it.second } / measured.size
    val dg2 = measured.sumOf { (g, _) -> (g - gMean) * (g - gMean) }
    if (dg2 < 1e-6) return null
    val slope = measured.sumOf { (g, v) -> (g - gMean) * (v - vMean) } / dg2
    if (slope <= 0.0) return null // inverse depth must grow towards the camera
    val fittedSpan = slope * (measured.maxOf { it.first } - measured.minOf { it.first })
    if (fittedSpan < .08 * abs(vMean)) return null
    var residual = 0.0
    var total = 0.0
    for ((g, v) in measured) {
        val e = v - (vMean + slope * (g - gMean))
        residual += e * e
        total += (v - vMean) * (v - vMean)
    }
    if (total < 1e-8) return null
    val r2 = 1.0 - residual / total
    if (r2 < FloorPerspective.MIN_FIT_R2) return null
    val ranges = measured.map { 1.0 / it.first }
    return FloorColumnFit(x, slope, vMean - slope * gMean, r2,
        ranges.min(), ranges.max(), measured)
}
