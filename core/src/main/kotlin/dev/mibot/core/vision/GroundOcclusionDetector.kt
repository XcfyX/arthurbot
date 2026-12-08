package dev.mibot.core.vision

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt

/**
 * Metric evidence that a surface stands on the floor at `rangeM` and `bearingRad`,
 * obtained without any detector class for that object.
 */
data class GroundOcclusionHit(
    val bearingRad: Double,
    val rangeM: Double,
    val confidence: Double,
    val observedAtMs: Long,
) {
    /**
     * Half-width inside LocalMetricObstacleProjection's gate (<= 0.35 * range and
     * <= 0.55 m). With MIN_RANGE_M at 0.35 m both bounds hold for the whole range, so
     * a detected hit is never rejected upstream or silently narrowed.
     */
    val uncertaintyMeters: Double get() = (.28 * rangeM).coerceIn(.12, .55)
}

/**
 * Ground-occlusion detection: a pixel whose relative inverse depth is significantly
 * larger than this same frame's calibrated floor profile at that image row cannot be
 * floor — something is standing there.
 *
 * Why this is not "a depth map treated as distance":
 *  - The metric scale comes from the camera geometry (height + pitch + focal length),
 *    which turns a row into a ground range with no model involvement.
 *  - The model only has to rank depth *within one frame*, which is what its relative
 *    inverse depth supports. Its scale and offset are fitted per frame from columns
 *    that independently pass the flat-floor test.
 *  - For a pixel on the floor, inverseDepth ≈ a + b / groundRange holds by
 *    construction of the fit. A surface nearer than that floor value has a larger
 *    inverse depth by the same factor: ratio = (v - a) / (b / groundRange), and its
 *    range is groundRange / ratio.
 *
 * This deliberately does not need to recognise a box, a chair or a wall. It also
 * refuses to guess: without a geometrically valid floor profile in the same frame
 * the result is empty, and a frame whose ground band is mostly "occluded" is treated
 * as a bad profile (lifted robot, wall, changed pitch) rather than a wall of obstacles.
 */
object GroundOcclusionDetector {
    /** A surface this much nearer than the floor profile occludes it. */
    /**
     * How much nearer than the floor a surface must read. 1.30 caught specular floor
     * highlights and shallow MiDaS noise; a real standing object sits far above this.
     */
    private const val OCCLUSION_RATIO = 1.45

    /** Beyond this the ratio is not a plausible surface: it is a broken profile. */
    private const val MAX_PLAUSIBLE_RATIO = 6.0

    /**
     * How near an object may stand and still be reported.
     *
     * This was 0.60 m while the camera sat at 4.5 cm, because at that height the bottom
     * of the frame looked straight at the robot's own chassis lip (0.35-0.5 m) and
     * painting that as BLOCKED walled the robot in. It also made everything inside 0.6 m
     * invisible, which silently disabled the 0.32 m imminent-obstacle STOP: that stop
     * reads this same obstacle list, so it could never see anything to stop for.
     *
     * At a 10 cm mount the chassis lip sits about 51 degrees below the optical axis while
     * the bottom of the frame only reaches ~28 degrees, so the robot is no longer in its
     * own view and the near band is free to be used again.
     */
    private const val MIN_RANGE_M = .25
    private const val MAX_RANGE_M = 2.60
    /** Rows whose floor range is up to this far are evaluated; the profile is still fitted near. */
    private const val MAX_SCAN_RANGE_M = 2.60
    private const val MAX_ABS_BEARING_RAD = 1.05
    private const val BEARING_BIN_RAD = .06
    private const val MIN_BIN_SAMPLES = 5
    /**
     * A frame whose ground band is almost entirely "occluded" is a bad profile (lifted
     * robot, wall in front, changed pitch), not a wall of obstacles. A real room with
     * chairs, a box and a shelf legitimately measures 50-60%, so the guard has to sit
     * above that or it rejects good frames.
     */
    private const val MAX_OCCLUDED_FRACTION = .85
    private const val MAX_HITS = 16

    /**
     * Why the last call returned what it did. Field diagnosis only: no decision reads this,
     * and a caller that ignores it behaves exactly the same.
     */
    @Volatile
    var lastDiagnostic: String = "INIT"
        private set

    /**
     * True when the last call actually completed a scan. A rejected frame (no floor
     * profile, too few pixels) is not evidence that the obstacle went away, so callers
     * must not treat its empty result as a fresh, negative observation.
     */
    @Volatile
    var lastScanValid: Boolean = false
        private set

    /**
     * @param disparity relative inverse depth, larger = nearer; values need not be metric.
     * @return one hit per accepted bearing bin, nearest-first, empty when the floor
     *         profile is missing or untrustworthy.
     */
    fun detect(
        disparity: FloatArray,
        width: Int,
        height: Int,
        intrinsics: CameraIntrinsics?,
        capturedAtMs: Long,
    ): List<GroundOcclusionHit> {
        lastScanValid = false
        if (capturedAtMs < 0 || disparity.size != width * height) {
            lastDiagnostic = "BAD_INPUT size=\${disparity.size} need=\${width * height}"
            return emptyList()
        }
        val s = intrinsics?.scaledTo(width, height) ?: run {
            lastDiagnostic = "NO_INTRINSICS"
            return emptyList()
        }
        val rows = FloorPerspective.fitRows(s, height)
        if (rows.size < 4) {
            lastDiagnostic = "FEW_FIT_ROWS=\${rows.size}"
            return emptyList()
        }

        val profile = fitFrameProfile(disparity, width, height, s, rows) ?: run {
            lastDiagnostic = "NO_FLOOR_PROFILE rows=${rows.size} fitRows=${FloorPerspective.fitRows(s, height).size}"
            return emptyList()
        }

        // Walk the ground band densely in X: one hit per bearing bin, not one per sector.
        val step = maxOf(2, width / 64)
        val rangesByBin = HashMap<Int, ArrayList<Double>>()
        val ratiosByBin = HashMap<Int, ArrayList<Double>>()
        var groundPixels = 0
        var occludedPixels = 0
        for (y in 0 until height) {
            // Only rows that map to a real ground range; the horizon is not floor.
            val groundRange = FloorPerspective.rowGroundRange(y, s) ?: continue
            if (groundRange !in MIN_RANGE_M..MAX_SCAN_RANGE_M) continue
            val inverseGround = 1.0 / groundRange
            // predicted - a == slope / groundRange, always positive for a valid profile.
            val scale = profile.slope * inverseGround
            if (scale <= 1e-9) continue
            var x = 0
            while (x < width) {
                val value = FloorPerspective.inverseDepthAt(disparity, width, x, y)
                if (value != null) {
                    groundPixels++
                    val ratio = (value - profile.intercept) / scale
                    if (ratio >= OCCLUSION_RATIO) {
                        occludedPixels++
                        // Anything beyond this is not a surface at a plausible distance.
                        if (ratio <= MAX_PLAUSIBLE_RATIO) {
                            val range = groundRange / ratio
                            val bearing = atan((s.cx - x) / s.fx)
                            if (range in MIN_RANGE_M..MAX_RANGE_M &&
                                abs(bearing) <= MAX_ABS_BEARING_RAD) {
                                val bin = (bearing / BEARING_BIN_RAD).roundToInt()
                                rangesByBin.getOrPut(bin) { ArrayList() }.add(range)
                                ratiosByBin.getOrPut(bin) { ArrayList() }.add(ratio)
                            }
                        }
                    }
                }
                x += step
            }
        }
        if (groundPixels < 400) {
            lastDiagnostic = "FEW_GROUND_PIXELS=\$groundPixels"
            return emptyList()
        }
        // A profile that calls most of the ground band occluded is wrong, not clairvoyant.
        if (occludedPixels > groundPixels * MAX_OCCLUDED_FRACTION) {
            lastDiagnostic = "TOO_MUCH_OCCLUSION \$occludedPixels/\$groundPixels"
            return emptyList()
        }

        // From here the scan is trustworthy, even if it finds nothing.
        lastScanValid = true
        val hits = ArrayList<GroundOcclusionHit>()
        for ((bin, ranges) in rangesByBin) {
            if (ranges.size < MIN_BIN_SAMPLES) continue
            val sortedRanges = ranges.sorted()
            // The nearest quartile: a nearer surface is the safety-relevant one.
            val range = sortedRanges[(sortedRanges.size * 0.25).toInt()
                .coerceIn(0, sortedRanges.size - 1)]
            val sortedRatios = ratiosByBin.getValue(bin).sorted()
            val medianRatio = sortedRatios[sortedRatios.size / 2]
            val excess = ((medianRatio - OCCLUSION_RATIO) / OCCLUSION_RATIO).coerceIn(0.0, 1.0)
            val support = (ranges.size.toDouble() / 12.0).coerceIn(0.0, 1.0)
            hits += GroundOcclusionHit(
                bearingRad = bin * BEARING_BIN_RAD,
                rangeM = range,
                confidence = (0.45 + 0.15 * excess + 0.08 * support).coerceIn(.45, .68),
                observedAtMs = capturedAtMs,
            )
        }
        lastDiagnostic = "OK ground=$groundPixels occluded=$occludedPixels " +
            "bins=${rangesByBin.size} hits=${hits.size}"
        return hits.sortedBy { abs(it.bearingRad) }.take(MAX_HITS)
    }

    /**
     * The frame's floor profile, pooled only from columns that individually pass the
     * flat-floor test. Pooling keeps one odd column from setting the metric scale.
     */
    private fun fitFrameProfile(
        disparity: FloatArray,
        width: Int,
        height: Int,
        s: ScaledIntrinsics,
        rows: List<Int>,
    ): FloorColumnFit? {
        val pool = ArrayList<Pair<Double, Double>>()
        var columns = 0
        for (fractionX in FloorPerspective.COLUMN_FRACTIONS) {
            val x = (fractionX * (width - 1)).toInt()
            val fit = fitFloorColumn(disparity, width, height, x, s, rows) ?: continue
            pool += fit.samples
            columns++
        }
        if (columns < 3 || pool.size < 18) return null
        val gMean = pool.sumOf { it.first } / pool.size
        val vMean = pool.sumOf { it.second } / pool.size
        val dg2 = pool.sumOf { (g, _) -> (g - gMean) * (g - gMean) }
        if (dg2 < 1e-6) return null
        val slope = pool.sumOf { (g, v) -> (g - gMean) * (v - vMean) } / dg2
        if (slope <= 0.0) return null
        var residual = 0.0
        var total = 0.0
        for ((g, v) in pool) {
            val e = v - (vMean + slope * (g - gMean))
            residual += e * e
            total += (v - vMean) * (v - vMean)
        }
        if (total < 1e-8) return null
        // Looser than the per-column test: this pools many short columns.
        if (1.0 - residual / total < .85) return null
        // Robust second pass. An object standing on the floor contributes a few samples at
        // far too large an inverse depth and tilts the slope; that bias then makes every
        // detected obstacle read much closer than it is (a box at 1.10 m reported ~0.7 m),
        // which paints BLOCKED over the ground in front of the robot and leaves the planner
        // no corridor at all. Drop the worst residuals and refit once.
        val rms = kotlin.math.sqrt(residual / pool.size)
        val kept = if (rms > 1e-9) pool.filter { (g, v) ->
            kotlin.math.abs(v - (vMean + slope * (g - gMean))) <= 2.5 * rms
        } else pool
        val (fg, fv, slope2, intercept2) = if (kept.size >= 12 && kept.size < pool.size) {
            val gm = kept.sumOf { it.first } / kept.size
            val vm = kept.sumOf { it.second } / kept.size
            val dg = kept.sumOf { (g, _) -> (g - gm) * (g - gm) }
            val sl = if (dg < 1e-6) slope else kept.sumOf { (g, v) -> (g - gm) * (v - vm) } / dg
            if (sl > 0.0) Quad(gm, vm, sl, vm - sl * gm) else Quad(gMean, vMean, slope, vMean - slope * gMean)
        } else Quad(gMean, vMean, slope, vMean - slope * gMean)
        var residual2 = 0.0
        var total2 = 0.0
        for ((g, v) in (if (kept.size >= 12 && kept.size < pool.size) kept else pool)) {
            val e = v - (fv + slope2 * (g - fg))
            residual2 += e * e
            total2 += (v - fv) * (v - fv)
        }
        if (total2 < 1e-8 || 1.0 - residual2 / total2 < .80) return null
        val ranges = pool.map { 1.0 / it.first }
        return FloorColumnFit(0, slope2, intercept2, 1.0 - residual2 / total2,
            ranges.min(), ranges.max(), pool)
    }
    private data class Quad(val g: Double, val v: Double, val slope: Double, val intercept: Double)
}
