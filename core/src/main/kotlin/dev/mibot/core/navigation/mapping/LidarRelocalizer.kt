package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tuning and fail-closed acceptance thresholds for [LidarRelocalizer].
 */
data class RelocalizeConfig(
    val minValidBins: Int = 15,
    val coarseStepCells: Int = 3,
    val coarseAngleStepDeg: Int = 6,
    val fineSearchCells: Int = 3,
    val fineAngleHalfDeg: Int = 8,
    val fineAngleStepDeg: Int = 2,
    val topKPeaks: Int = 12,
    val peakSeparationM: Double = 0.35,
    val peakSeparationRad: Double = Math.toRadians(25.0),
    /** Minimum mean normalized endpoint score [0..1] to accept a global pose fix. */
    val minAcceptScore: Double = 0.32,
    /** Minimum fraction of valid rays landing within 2 cells (10cm) of an occupied wall. */
    val minHitFraction: Double = 0.35,
    /** Minimum score gap over the best spatially distinct rival peak to reject symmetry. */
    val minAmbiguityMargin: Double = 0.025,
)

/** Outcome of one global 2D relocalization attempt against an [OccupancyGrid]. */
data class RelocalizeResult(
    val accepted: Boolean,
    val pose: Pose2D? = null,
    val score: Double = 0.0,
    val secondBestScore: Double = 0.0,
    val hitFraction: Double = 0.0,
    val reason: String = "OK",
    val elapsedMs: Long = 0L,
)

/**
 * Global 2D lidar relocalizer (kidnapped-robot / post-move / cross-reboot).
 *
 * Uses a 3-stage coarse-to-fine correlative scan search over all observed FREE
 * cells of a saved [OccupancyGrid], refined to sub-cell accuracy by
 * [GaussNewtonScanMatcher]. Fails closed whenever the scan has too few beams,
 * the best match score is below threshold, or a distinct rival pose scores
 * nearly as well (e.g. a symmetric corridor).
 */
class LidarRelocalizer(
    private val config: RelocalizeConfig = RelocalizeConfig(),
    private val refiner: GaussNewtonScanMatcher = GaussNewtonScanMatcher(),
) {
    private data class Candidate(val x: Int, val y: Int, val yawRad: Double, val score: Double)

    fun relocalize(
        sweep: LidarSweep,
        grid: OccupancyGrid,
        maxRangeM: Double = grid.maxRangeM,
    ): RelocalizeResult {
        val startNs = System.nanoTime()
        val ranges = sweep.rangesM
        if (ranges == null || !sweep.hasRanges || sweep.validBins < config.minValidBins) {
            return RelocalizeResult(
                accepted = false,
                reason = "TOO_FEW_BEAMS",
                elapsedMs = elapsedMs(startNs),
            )
        }

        // Collect valid (bearing, range) beams once.
        val beamCount = ranges.count { it.isFinite() && it > 0.05 && it <= maxRangeM }
        if (beamCount < config.minValidBins) {
            return RelocalizeResult(
                accepted = false,
                reason = "TOO_FEW_IN_RANGE_BEAMS",
                elapsedMs = elapsedMs(startNs),
            )
        }
        val beamBearings = DoubleArray(beamCount)
        val beamRanges = DoubleArray(beamCount)
        var bi = 0
        for (bin in ranges.indices) {
            val r = ranges[bin]
            if (!r.isFinite() || r <= 0.05 || r > maxRangeM) continue
            beamBearings[bi] = Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            beamRanges[bi] = r
            bi++
        }

        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM

        // Find observed FREE cells and build blurred coarse & sharp fine likelihood fields.
        val coarseField = FloatArray(w * h)
        val fineField = FloatArray(w * h)
        var occupiedCount = 0
        val freeXs = IntArray(w * h)
        val freeYs = IntArray(w * h)
        var freeCount = 0

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                when (grid.stateAt(x, y)) {
                    GridCellState.OCCUPIED -> {
                        occupiedCount++
                        splat(coarseField, w, h, x, y, 3, COARSE_KERNEL)
                        splat(fineField, w, h, x, y, 2, FINE_KERNEL)
                    }
                    GridCellState.FREE -> {
                        freeXs[freeCount] = x
                        freeYs[freeCount] = y
                        freeCount++
                    }
                    GridCellState.UNKNOWN -> Unit
                }
            }
        }
        if (occupiedCount < 10 || freeCount < 4) {
            return RelocalizeResult(
                accepted = false,
                reason = "MAP_TOO_SPARSE",
                elapsedMs = elapsedMs(startNs),
            )
        }

        // Stage 1: Coarse search over strided FREE cells x 36 headings.
        val step = config.coarseStepCells.coerceAtLeast(1)
        val angleCount = (360 / config.coarseAngleStepDeg).coerceAtLeast(12)
        val angleStepRad = PoseMath.TWO_PI / angleCount
        val dxCells = Array(angleCount) { IntArray(beamCount) }
        val dyCells = Array(angleCount) { IntArray(beamCount) }
        for (ai in 0 until angleCount) {
            val yaw = PoseMath.normalizeAngle(ai * angleStepRad)
            val dxs = dxCells[ai]
            val dys = dyCells[ai]
            for (k in 0 until beamCount) {
                val a = yaw + beamBearings[k]
                dxs[k] = kotlin.math.round((beamRanges[k] * cos(a)) / res).toInt()
                dys[k] = kotlin.math.round((beamRanges[k] * sin(a)) / res).toInt()
            }
        }

        val coarseCandidates = ArrayList<Candidate>(256)
        val invBeams = 1.0 / beamCount
        for (fi in 0 until freeCount) {
            val cx = freeXs[fi]
            val cy = freeYs[fi]
            if (cx % step != 0 || cy % step != 0) continue
            for (ai in 0 until angleCount) {
                val dxs = dxCells[ai]
                val dys = dyCells[ai]
                var sum = 0f
                for (k in 0 until beamCount) {
                    val tx = cx + dxs[k]
                    val ty = cy + dys[k]
                    if (tx in 0 until w && ty in 0 until h) {
                        sum += coarseField[ty * w + tx]
                    }
                }
                val score = sum * invBeams
                if (score >= config.minAcceptScore * 0.55) {
                    coarseCandidates.add(
                        Candidate(cx, cy, PoseMath.normalizeAngle(ai * angleStepRad), score),
                    )
                }
            }
        }
        if (coarseCandidates.isEmpty()) {
            return RelocalizeResult(
                accepted = false,
                reason = "NO_COARSE_MATCH",
                elapsedMs = elapsedMs(startNs),
            )
        }

        // Non-maximum suppression to keep top-K spatially/angularly distinct peaks.
        coarseCandidates.sortByDescending { it.score }
        val peaks = ArrayList<Candidate>(config.topKPeaks)
        val sepCellsSq = (config.peakSeparationM / res) * (config.peakSeparationM / res)
        for (c in coarseCandidates) {
            val tooClose = peaks.any { p ->
                val dx = (c.x - p.x).toDouble()
                val dy = (c.y - p.y).toDouble()
                dx * dx + dy * dy < sepCellsSq &&
                    abs(PoseMath.angleDelta(c.yawRad, p.yawRad)) < config.peakSeparationRad
            }
            if (!tooClose) {
                peaks.add(c)
                if (peaks.size >= config.topKPeaks) break
            }
        }

        // Stage 2: Fine search around each coarse peak on fineField.
        val fineAngles = (-config.fineAngleHalfDeg..config.fineAngleHalfDeg step config.fineAngleStepDeg.coerceAtLeast(1))
            .map { Math.toRadians(it.toDouble()) }
        val finePeaks = ArrayList<Pair<Pose2D, Double>>(peaks.size)
        for (peak in peaks) {
            var bestPose = cellCenterPose(grid, peak.x, peak.y, peak.yawRad)
            var bestScore = -1.0
            for (dYaw in fineAngles) {
                val yaw = PoseMath.normalizeAngle(peak.yawRad + dYaw)
                val dxs = IntArray(beamCount)
                val dys = IntArray(beamCount)
                for (k in 0 until beamCount) {
                    val a = yaw + beamBearings[k]
                    dxs[k] = kotlin.math.round((beamRanges[k] * cos(a)) / res).toInt()
                    dys[k] = kotlin.math.round((beamRanges[k] * sin(a)) / res).toInt()
                }
                for (dy in -config.fineSearchCells..config.fineSearchCells) {
                    val y = peak.y + dy
                    if (y !in 0 until h) continue
                    for (dx in -config.fineSearchCells..config.fineSearchCells) {
                        val x = peak.x + dx
                        if (x !in 0 until w) continue
                        if (grid.stateAt(x, y) != GridCellState.FREE) continue
                        var sum = 0f
                        for (k in 0 until beamCount) {
                            val tx = x + dxs[k]
                            val ty = y + dys[k]
                            if (tx in 0 until w && ty in 0 until h) {
                                sum += fineField[ty * w + tx]
                            }
                        }
                        val score = sum * invBeams
                        if (score > bestScore) {
                            bestScore = score
                            bestPose = cellCenterPose(grid, x, y, yaw)
                        }
                    }
                }
            }
            if (bestScore > 0.0) {
                finePeaks.add(bestPose to bestScore)
            }
        }
        if (finePeaks.isEmpty()) {
            return RelocalizeResult(
                accepted = false,
                reason = "NO_FINE_MATCH",
                elapsedMs = elapsedMs(startNs),
            )
        }
        finePeaks.sortByDescending { it.second }

        // Stage 3: Sub-cell Gauss-Newton refinement on top 3 fine peaks, pick the strongest valid pose.
        var finalPose = finePeaks[0].first
        var bestEval = evaluatePose(finalPose, beamBearings, beamRanges, grid, fineField)
        for (idx in 0 until min(3, finePeaks.size)) {
            val prior = finePeaks[idx].first
            val refined = refiner.refine(prior, sweep, grid, ScanMatchLimits(minValidBins = config.minValidBins))
            val candidate = if (refined.accepted && refined.pose.isFinite &&
                grid.worldToCell(refined.pose.xM, refined.pose.yM)?.let { grid.stateAt(it.x, it.y) == GridCellState.FREE } == true
            ) {
                refined.pose
            } else {
                prior
            }
            val ev = evaluatePose(candidate, beamBearings, beamRanges, grid, fineField)
            if (ev.first > bestEval.first) {
                bestEval = ev
                finalPose = candidate
            }
        }

        val (finalScore, hitFraction) = bestEval
        // Find strongest spatially/angularly distinct rival peak.
        var rivalScore = 0.0
        for (i in 1 until finePeaks.size) {
            val cand = finePeaks[i].first
            val dist = PoseMath.distance(finalPose, cand)
            val dYaw = abs(PoseMath.angleDelta(finalPose.yawRad, cand.yawRad))
            if (dist >= config.peakSeparationM || dYaw >= config.peakSeparationRad) {
                rivalScore = max(rivalScore, finePeaks[i].second)
                break
            }
        }

        val margin = finalScore - rivalScore
        val reason = when {
            finalScore < config.minAcceptScore -> "LOW_SCORE"
            hitFraction < config.minHitFraction -> "LOW_HIT_FRACTION"
            rivalScore > 0.0 && margin < config.minAmbiguityMargin -> "AMBIGUOUS_SYMMETRY"
            else -> "OK"
        }
        return RelocalizeResult(
            accepted = reason == "OK",
            pose = finalPose,
            score = finalScore,
            secondBestScore = rivalScore,
            hitFraction = hitFraction,
            reason = reason,
            elapsedMs = elapsedMs(startNs),
        )
    }

    /**
     * Fast O(beams) pose consistency check against [grid] without allocating full likelihood fields.
     * Used as a map-corruption guard before incrementally integrating a live sweep into a loaded map:
     * if the robot was kidnapped / moved by hand / drifted, [first] (score) and [second] (hitFraction)
     * drop sharply so the caller freezes map writes and triggers automatic global relocalization.
     */
    fun scorePoseConsistency(sweep: LidarSweep, grid: OccupancyGrid, pose: Pose2D): Pair<Double, Double> {
        if (!sweep.hasRanges || !pose.isFinite) return 0.0 to 0.0
        val ranges = sweep.rangesM ?: return 0.0 to 0.0
        val maxRangeM = grid.maxRangeM
        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        var sum = 0.0
        var hits = 0
        var count = 0
        for (bin in ranges.indices) {
            val r = ranges[bin]
            if (!r.isFinite() || r <= 0.05 || r > maxRangeM) continue
            val bearing = Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            val a = pose.yawRad + bearing
            val wx = pose.xM + r * cos(a)
            val wy = pose.yM + r * sin(a)
            val gx = floor((wx - grid.originXM) / res).toInt()
            val gy = floor((wy - grid.originYM) / res).toInt()
            count++
            var best = 0f
            for (dy in -2..2) {
                val ny = gy + dy
                if (ny !in 0 until h) continue
                for (dx in -2..2) {
                    val nx = gx + dx
                    if (nx !in 0 until w) continue
                    if (grid.stateAt(nx, ny) == GridCellState.OCCUPIED) {
                        val v = FINE_KERNEL[max(abs(dx), abs(dy))]
                        if (v > best) best = v
                    }
                }
            }
            sum += best
            if (best >= 0.35f) hits++
        }
        if (count < config.minValidBins) return 0.0 to 0.0
        return (sum / count) to (hits.toDouble() / count)
    }

    private fun evaluatePose(
        pose: Pose2D,
        beamBearings: DoubleArray,
        beamRanges: DoubleArray,
        grid: OccupancyGrid,
        fineField: FloatArray,
    ): Pair<Double, Double> {
        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        var sum = 0.0
        var hits = 0
        for (k in beamBearings.indices) {
            val a = pose.yawRad + beamBearings[k]
            val wx = pose.xM + beamRanges[k] * cos(a)
            val wy = pose.yM + beamRanges[k] * sin(a)
            val gx = floor((wx - grid.originXM) / res).toInt()
            val gy = floor((wy - grid.originYM) / res).toInt()
            if (gx in 0 until w && gy in 0 until h) {
                val v = fineField[gy * w + gx]
                sum += v
                if (v >= 0.35f) hits++
            }
        }
        val n = beamBearings.size.coerceAtLeast(1)
        return (sum / n) to (hits.toDouble() / n)
    }

    private fun cellCenterPose(grid: OccupancyGrid, x: Int, y: Int, yawRad: Double): Pose2D =
        Pose2D(
            xM = grid.originXM + (x + 0.5) * grid.resolutionM,
            yM = grid.originYM + (y + 0.5) * grid.resolutionM,
            yawRad = yawRad,
        )

    private fun splat(field: FloatArray, w: Int, h: Int, cx: Int, cy: Int, radius: Int, kernel: FloatArray) {
        for (dy in -radius..radius) {
            val y = cy + dy
            if (y !in 0 until h) continue
            val row = y * w
            for (dx in -radius..radius) {
                val x = cx + dx
                if (x !in 0 until w) continue
                val dist = max(abs(dx), abs(dy))
                val v = kernel[dist]
                val idx = row + x
                if (v > field[idx]) field[idx] = v
            }
        }
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

    companion object {
        private val COARSE_KERNEL = floatArrayOf(1.0f, 0.72f, 0.40f, 0.18f)
        private val FINE_KERNEL = floatArrayOf(1.0f, 0.72f, 0.35f)
    }
}
