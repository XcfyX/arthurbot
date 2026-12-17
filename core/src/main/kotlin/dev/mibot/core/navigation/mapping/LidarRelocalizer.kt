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
    /** Multiplicative penalty weight applied to the fraction of beams piercing solid OCCUPIED walls. */
    val rayPiercePenalty: Double = 0.75,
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
 * nearly as well (e.g. a symmetric corridor), and supports multi-frame active
 * disambiguation via [relocalizeMultiFrame].
 */
class LidarRelocalizer(
    private val config: RelocalizeConfig = RelocalizeConfig(),
    private val mount: LidarMountExtrinsics = LidarMountExtrinsics.IDENTITY,
    private val deskewEnabled: Boolean = true,
    private val filterFlyingPixels: Boolean = false,
    private val refiner: GaussNewtonScanMatcher = GaussNewtonScanMatcher(
        mount = mount,
        deskewEnabled = deskewEnabled,
        filterFlyingPixels = filterFlyingPixels,
    ),
) {
    private data class Candidate(val x: Int, val y: Int, val yawRad: Double, val score: Double)

    private class CachedFields(
        val grid: OccupancyGrid,
        val version: Long,
        val coarseField: FloatArray,
        val fineField: FloatArray,
        val freeXs: IntArray,
        val freeYs: IntArray,
        val freeCount: Int,
        val occupiedCount: Int,
    )

    private var cachedFields: CachedFields? = null

    private fun fieldsFor(grid: OccupancyGrid): CachedFields {
        val existing = cachedFields
        if (existing != null && existing.grid === grid && existing.version == grid.mutationVersion) {
            return existing
        }
        val w = grid.width
        val h = grid.height
        val coarseField = FloatArray(w * h)
        val fineField = FloatArray(w * h)
        val freeXs = IntArray(w * h)
        val freeYs = IntArray(w * h)
        var occupiedCount = 0
        var freeCount = 0
        for (y in 0 until h) {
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
        val built = CachedFields(
            grid = grid,
            version = grid.mutationVersion,
            coarseField = coarseField,
            fineField = fineField,
            freeXs = freeXs,
            freeYs = freeYs,
            freeCount = freeCount,
            occupiedCount = occupiedCount,
        )
        cachedFields = built
        return built
    }

    private fun extractRelocBeams(sweep: LidarSweep, maxRangeM: Double): List<DeskewedBeam> =
        LidarSweepProcessor.extractBeams(
            sweep = sweep,
            maxRangeM = maxRangeM,
            mount = mount,
            deskewEnabled = deskewEnabled,
            filterFlyingPixels = filterFlyingPixels,
            minRangeM = 0.05,
        ).filter { !it.truncated }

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

        val beams = extractRelocBeams(sweep, maxRangeM)
        val beamCount = beams.size
        if (beamCount < config.minValidBins) {
            return RelocalizeResult(
                accepted = false,
                reason = "TOO_FEW_IN_RANGE_BEAMS",
                elapsedMs = elapsedMs(startNs),
            )
        }
        val beamXs = DoubleArray(beamCount) { beams[it].endpointRobotX }
        val beamYs = DoubleArray(beamCount) { beams[it].endpointRobotY }

        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM

        val fields = fieldsFor(grid)
        val coarseField = fields.coarseField
        val fineField = fields.fineField
        val freeXs = fields.freeXs
        val freeYs = fields.freeYs
        val freeCount = fields.freeCount
        if (fields.occupiedCount < 10 || freeCount < 4) {
            return RelocalizeResult(
                accepted = false,
                reason = "MAP_TOO_SPARSE",
                elapsedMs = elapsedMs(startNs),
            )
        }

        // Stage 1: Coarse search over strided FREE cells x headings.
        val step = config.coarseStepCells.coerceAtLeast(1)
        val angleStepDeg = config.coarseAngleStepDeg.coerceIn(1, 30)
        val angleCount = (360 / angleStepDeg).coerceAtLeast(12)
        val angleStepRad = PoseMath.TWO_PI / angleCount
        val dxCells = Array(angleCount) { IntArray(beamCount) }
        val dyCells = Array(angleCount) { IntArray(beamCount) }
        for (ai in 0 until angleCount) {
            val yaw = PoseMath.normalizeAngle(ai * angleStepRad)
            val c = cos(yaw)
            val s = sin(yaw)
            val dxs = dxCells[ai]
            val dys = dyCells[ai]
            for (k in 0 until beamCount) {
                dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
            }
        }

        val invBeams = 1.0 / beamCount
        val coarseCandidates = ArrayList<Candidate>(256)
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
                if (score >= 0.20) {
                    coarseCandidates.add(Candidate(cx, cy, PoseMath.normalizeAngle(ai * angleStepRad), score))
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

        // Stage 2: Fine search around top-K coarse peaks against sharp fineField.
        val fineHalf = config.fineAngleHalfDeg.coerceAtLeast(0)
        val fineAngles = (-fineHalf..fineHalf step config.fineAngleStepDeg.coerceAtLeast(1))
            .map { Math.toRadians(it.toDouble()) }
        val finePeaks = ArrayList<Pair<Pose2D, Double>>(peaks.size)

        for (peak in peaks) {
            var bestPose = cellCenterPose(grid, peak.x, peak.y, peak.yawRad)
            var bestScore = -1.0
            for (dYaw in fineAngles) {
                val yaw = PoseMath.normalizeAngle(peak.yawRad + dYaw)
                val c = cos(yaw)
                val s = sin(yaw)
                val dxs = IntArray(beamCount)
                val dys = IntArray(beamCount)
                for (k in 0 until beamCount) {
                    dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                    dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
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
        val scoredFinePeaks = finePeaks.map { (pose, _) ->
            val ev = evaluatePose(pose, beams, grid, fineField)
            pose to ev.first
        }.sortedByDescending { it.second }

        // Stage 3: Sub-cell Gauss-Newton refinement on top 4 distinct fine peaks, pick the strongest valid pose.
        var finalPose = scoredFinePeaks[0].first
        var bestEval = evaluatePose(finalPose, beams, grid, fineField)
        val refinedEvalList = ArrayList<Pair<Pose2D, Double>>(4)
        for (idx in 0 until min(4, scoredFinePeaks.size)) {
            val prior = scoredFinePeaks[idx].first
            val refined = refiner.refine(prior, sweep, grid, ScanMatchLimits(minValidBins = config.minValidBins))
            val candidate = if (refined.accepted && refined.pose.isFinite &&
                grid.worldToCell(refined.pose.xM, refined.pose.yM)?.let { grid.stateAt(it.x, it.y) == GridCellState.FREE } == true
            ) {
                refined.pose
            } else {
                prior
            }
            val ev = evaluatePose(candidate, beams, grid, fineField)
            refinedEvalList.add(candidate to ev.first)
            if (ev.first > bestEval.first) {
                bestEval = ev
                finalPose = candidate
            }
        }

        val (finalScore, hitFraction) = bestEval
        // Find strongest spatially/angularly distinct rival peak.
        var rivalScore = 0.0
        for ((cand, sc) in refinedEvalList) {
            val dist = PoseMath.distance(finalPose, cand)
            val dYaw = abs(PoseMath.angleDelta(finalPose.yawRad, cand.yawRad))
            if (dist >= config.peakSeparationM || dYaw >= config.peakSeparationRad) {
                rivalScore = max(rivalScore, sc)
            }
        }
        for (i in 1 until scoredFinePeaks.size) {
            val cand = scoredFinePeaks[i].first
            val dist = PoseMath.distance(finalPose, cand)
            val dYaw = abs(PoseMath.angleDelta(finalPose.yawRad, cand.yawRad))
            if (dist >= config.peakSeparationM || dYaw >= config.peakSeparationRad) {
                rivalScore = max(rivalScore, scoredFinePeaks[i].second)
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
     * Fast local correlative + Gauss-Newton pose refinement around a prior pose.
     * Searches `±maxPosWindowM` and `±maxYawWindowDeg` around [priorPose] using cached likelihood fields.
     */
    fun relocalizeLocal(
        sweep: LidarSweep,
        grid: OccupancyGrid,
        priorPose: Pose2D,
        maxRangeM: Double = grid.maxRangeM,
        maxPosWindowM: Double = 0.90,
        maxYawWindowDeg: Double = 45.0,
    ): RelocalizeResult {
        val startNs = System.nanoTime()
        if (!priorPose.isFinite || !sweep.hasRanges) {
            return RelocalizeResult(accepted = false, reason = "INVALID_INPUT", elapsedMs = elapsedMs(startNs))
        }
        val priorCell = grid.worldToCell(priorPose.xM, priorPose.yM)
            ?: return RelocalizeResult(accepted = false, reason = "PRIOR_OUT_OF_GRID", elapsedMs = elapsedMs(startNs))

        val beams = extractRelocBeams(sweep, maxRangeM)
        if (beams.size < config.minValidBins) {
            return RelocalizeResult(accepted = false, reason = "TOO_FEW_BEAMS", elapsedMs = elapsedMs(startNs))
        }

        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        val fineField = fieldsFor(grid).fineField
        val beamCount = beams.size
        val beamXs = DoubleArray(beamCount) { beams[it].endpointRobotX }
        val beamYs = DoubleArray(beamCount) { beams[it].endpointRobotY }
        val halfCells = kotlin.math.ceil(maxPosWindowM / res).toInt().coerceIn(2, 20)
        val halfDeg = kotlin.math.ceil(maxYawWindowDeg).toInt().coerceIn(6, 60)
        val invBeams = 1.0 / beamCount
        val allowUnknownStandCell = grid.stateAt(priorCell.x, priorCell.y) != GridCellState.FREE
        fun isStandableLocal(x: Int, y: Int): Boolean {
            val s = grid.stateAt(x, y)
            return s == GridCellState.FREE || (allowUnknownStandCell && s == GridCellState.UNKNOWN)
        }

        // Coarse pass inside local window (2-cell / 4-deg), keeping top-3 distinct peaks to avoid local minima.
        val localCoarse = ArrayList<Candidate>(64)
        for (dDeg in -halfDeg..halfDeg step 4) {
            val yaw = PoseMath.normalizeAngle(priorPose.yawRad + Math.toRadians(dDeg.toDouble()))
            val c = cos(yaw)
            val s = sin(yaw)
            val dxs = IntArray(beamCount)
            val dys = IntArray(beamCount)
            for (k in 0 until beamCount) {
                dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
            }
            for (dy in -halfCells..halfCells step 2) {
                val y = priorCell.y + dy
                if (y !in 0 until h) continue
                for (dx in -halfCells..halfCells step 2) {
                    val x = priorCell.x + dx
                    if (x !in 0 until w) continue
                    if (!isStandableLocal(x, y)) continue
                    var sum = 0f
                    for (k in 0 until beamCount) {
                        val tx = x + dxs[k]
                        val ty = y + dys[k]
                        if (tx in 0 until w && ty in 0 until h) sum += fineField[ty * w + tx]
                    }
                    val score = sum * invBeams
                    if (score > 0.0) {
                        localCoarse.add(Candidate(x, y, yaw, score))
                    }
                }
            }
        }

        if (localCoarse.isEmpty()) {
            return RelocalizeResult(accepted = false, reason = "NO_LOCAL_MATCH", elapsedMs = elapsedMs(startNs))
        }
        localCoarse.sortByDescending { it.score }
        val localPeaks = ArrayList<Candidate>(3)
        val localYawSep = Math.toRadians(10.0)
        for (cand in localCoarse) {
            val tooClose = localPeaks.any { peak ->
                abs(cand.x - peak.x) <= 2 && abs(cand.y - peak.y) <= 2 &&
                    abs(PoseMath.angleDelta(cand.yawRad, peak.yawRad)) < localYawSep
            }
            if (!tooClose) {
                localPeaks.add(cand)
                if (localPeaks.size >= 3) break
            }
        }

        // Fine 1-cell / 2-deg refinement around top local peaks
        var bestPose = priorPose
        var bestScore = -1.0
        for (peak in localPeaks) {
            for (dDeg in -6..6 step 2) {
                val yaw = PoseMath.normalizeAngle(peak.yawRad + Math.toRadians(dDeg.toDouble()))
                val c = cos(yaw)
                val s = sin(yaw)
                val dxs = IntArray(beamCount)
                val dys = IntArray(beamCount)
                for (k in 0 until beamCount) {
                    dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                    dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
                }
                for (dy in -2..2) {
                    val y = peak.y + dy
                    if (y !in 0 until h) continue
                    for (dx in -2..2) {
                        val x = peak.x + dx
                        if (x !in 0 until w) continue
                        if (!isStandableLocal(x, y)) continue
                        var sum = 0f
                        for (k in 0 until beamCount) {
                            val tx = x + dxs[k]
                            val ty = y + dys[k]
                            if (tx in 0 until w && ty in 0 until h) sum += fineField[ty * w + tx]
                        }
                        val score = sum * invBeams
                        if (score > bestScore) {
                            bestScore = score
                            bestPose = cellCenterPose(grid, x, y, yaw)
                        }
                    }
                }
            }
        }

        val refined = refiner.refine(bestPose, sweep, grid, ScanMatchLimits(minValidBins = config.minValidBins))
        val candidate = if (refined.accepted && refined.pose.isFinite &&
            grid.worldToCell(refined.pose.xM, refined.pose.yM)?.let { isStandableLocal(it.x, it.y) } == true
        ) {
            refined.pose
        } else {
            bestPose
        }
        val (finalScore, hitFraction) = evaluatePose(candidate, beams, grid, fineField)
        val ok = finalScore >= config.minAcceptScore && hitFraction >= config.minHitFraction
        return RelocalizeResult(
            accepted = ok,
            pose = candidate,
            score = finalScore,
            hitFraction = hitFraction,
            reason = if (ok) "LOCAL_OK" else "LOCAL_LOW_SCORE",
            elapsedMs = elapsedMs(startNs),
        )
    }

    /**
     * Fast O(beams) pose consistency check against [grid] without allocating full likelihood fields.
     */
    fun scorePoseConsistency(sweep: LidarSweep, grid: OccupancyGrid, pose: Pose2D): Pair<Double, Double> {
        if (!sweep.hasRanges || !pose.isFinite) return 0.0 to 0.0
        val beams = extractRelocBeams(sweep, grid.maxRangeM)
        if (beams.size < config.minValidBins) return 0.0 to 0.0
        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        var sum = 0.0
        var hits = 0
        for (beam in beams) {
            val (wx, wy) = PoseMath.robotToWorld(pose, beam.endpointRobotX, beam.endpointRobotY)
            val gx = floor((wx - grid.originXM) / res).toInt()
            val gy = floor((wy - grid.originYM) / res).toInt()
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
        return (sum / beams.size) to (hits.toDouble() / beams.size)
    }

    private fun evaluatePose(
        pose: Pose2D,
        beams: List<DeskewedBeam>,
        grid: OccupancyGrid,
        fineField: FloatArray,
    ): Pair<Double, Double> {
        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        var sum = 0.0
        var hits = 0
        var pierced = 0
        val penaltyWeight = config.rayPiercePenalty.coerceIn(0.0, 2.5)
        val rayStepM = res.coerceAtLeast(0.04)
        val endMarginM = (res * 3.5).coerceAtLeast(0.16)
        for (beam in beams) {
            val (ox, oy) = PoseMath.robotToWorld(pose, beam.originRobotX, beam.originRobotY)
            val (wx, wy) = PoseMath.robotToWorld(pose, beam.endpointRobotX, beam.endpointRobotY)
            val gx = floor((wx - grid.originXM) / res).toInt()
            val gy = floor((wy - grid.originYM) / res).toInt()
            if (gx in 0 until w && gy in 0 until h) {
                val v = fineField[gy * w + gx]
                sum += v
                if (v >= 0.35f) hits++
            }
            val dx = wx - ox
            val dy = wy - oy
            val r = sqrt(dx * dx + dy * dy)
            if (penaltyWeight > 0.0 && r > endMarginM + rayStepM) {
                val ux = dx / r
                val uy = dy / r
                var d = rayStepM
                val limit = r - endMarginM
                while (d < limit) {
                    val rx = floor((ox + d * ux - grid.originXM) / res).toInt()
                    val ry = floor((oy + d * uy - grid.originYM) / res).toInt()
                    if (rx in 0 until w && ry in 0 until h &&
                        grid.stateAt(rx, ry) == GridCellState.OCCUPIED &&
                        hasOccupied4Neighbor(grid, rx, ry)
                    ) {
                        pierced++
                        break
                    }
                    d += rayStepM
                }
            }
        }
        val n = beams.size.coerceAtLeast(1)
        val endpointScore = sum / n
        val pierceFraction = pierced.toDouble() / n
        val combinedScore = endpointScore * (1.0 - penaltyWeight * pierceFraction).coerceAtLeast(0.0)
        return combinedScore to (hits.toDouble() / n)
    }

    /** Returns true if `(x, y)` has at least one OCCUPIED 4-neighbor (solid wall, not an isolated 1-cell noise speck). */
    private fun hasOccupied4Neighbor(grid: OccupancyGrid, x: Int, y: Int): Boolean {
        val w = grid.width
        val h = grid.height
        return (x > 0 && grid.stateAt(x - 1, y) == GridCellState.OCCUPIED) ||
            (x + 1 < w && grid.stateAt(x + 1, y) == GridCellState.OCCUPIED) ||
            (y > 0 && grid.stateAt(x, y - 1) == GridCellState.OCCUPIED) ||
            (y + 1 < h && grid.stateAt(x, y + 1) == GridCellState.OCCUPIED)
    }

    private fun extractTopCandidates(
        sweep: LidarSweep,
        grid: OccupancyGrid,
        maxRangeM: Double,
        maxCandidates: Int = 6,
    ): List<Pose2D> {
        val beams = extractRelocBeams(sweep, maxRangeM)
        val beamCount = beams.size
        if (beamCount < config.minValidBins) return emptyList()
        val beamXs = DoubleArray(beamCount) { beams[it].endpointRobotX }
        val beamYs = DoubleArray(beamCount) { beams[it].endpointRobotY }
        val fields = fieldsFor(grid)
        if (fields.occupiedCount < 10 || fields.freeCount < 4) return emptyList()

        val w = grid.width
        val h = grid.height
        val res = grid.resolutionM
        val step = config.coarseStepCells.coerceAtLeast(1)
        val angleStepDeg = config.coarseAngleStepDeg.coerceIn(1, 30)
        val angleCount = (360 / angleStepDeg).coerceAtLeast(12)
        val angleStepRad = PoseMath.TWO_PI / angleCount
        val dxCells = Array(angleCount) { IntArray(beamCount) }
        val dyCells = Array(angleCount) { IntArray(beamCount) }
        for (ai in 0 until angleCount) {
            val yaw = PoseMath.normalizeAngle(ai * angleStepRad)
            val c = cos(yaw)
            val s = sin(yaw)
            val dxs = dxCells[ai]
            val dys = dyCells[ai]
            for (k in 0 until beamCount) {
                dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
            }
        }

        val invBeams = 1.0 / beamCount
        val coarseCandidates = ArrayList<Candidate>(256)
        for (fi in 0 until fields.freeCount) {
            val cx = fields.freeXs[fi]
            val cy = fields.freeYs[fi]
            if (cx % step != 0 || cy % step != 0) continue
            for (ai in 0 until angleCount) {
                val dxs = dxCells[ai]
                val dys = dyCells[ai]
                var sum = 0f
                for (k in 0 until beamCount) {
                    val tx = cx + dxs[k]
                    val ty = cy + dys[k]
                    if (tx in 0 until w && ty in 0 until h) sum += fields.coarseField[ty * w + tx]
                }
                val sc = sum * invBeams
                if (sc >= 0.20) {
                    coarseCandidates.add(Candidate(cx, cy, PoseMath.normalizeAngle(ai * angleStepRad), sc))
                }
            }
        }
        if (coarseCandidates.isEmpty()) return emptyList()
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

        val fineHalf = config.fineAngleHalfDeg.coerceAtLeast(0)
        val fineAngles = (-fineHalf..fineHalf step config.fineAngleStepDeg.coerceAtLeast(1))
            .map { Math.toRadians(it.toDouble()) }
        val finePeaks = ArrayList<Pair<Pose2D, Double>>(peaks.size)
        for (peak in peaks) {
            var bestPose = cellCenterPose(grid, peak.x, peak.y, peak.yawRad)
            var bestScore = -1.0
            for (dYaw in fineAngles) {
                val yaw = PoseMath.normalizeAngle(peak.yawRad + dYaw)
                val c = cos(yaw)
                val s = sin(yaw)
                val dxs = IntArray(beamCount)
                val dys = IntArray(beamCount)
                for (k in 0 until beamCount) {
                    dxs[k] = kotlin.math.round((beamXs[k] * c - beamYs[k] * s) / res).toInt()
                    dys[k] = kotlin.math.round((beamXs[k] * s + beamYs[k] * c) / res).toInt()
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
                            if (tx in 0 until w && ty in 0 until h) sum += fields.fineField[ty * w + tx]
                        }
                        val sc = sum * invBeams
                        if (sc > bestScore) {
                            bestScore = sc
                            bestPose = cellCenterPose(grid, x, y, yaw)
                        }
                    }
                }
            }
            if (bestScore > 0.0) {
                val ev = evaluatePose(bestPose, beams, grid, fields.fineField)
                finePeaks.add(bestPose to ev.first)
            }
        }
        finePeaks.sortByDescending { it.second }
        val refined = ArrayList<Pose2D>(min(maxCandidates, finePeaks.size))
        for (i in 0 until min(maxCandidates, finePeaks.size)) {
            val prior = finePeaks[i].first
            val gn = refiner.refine(prior, sweep, grid, ScanMatchLimits(minValidBins = config.minValidBins))
            val cand = if (gn.accepted && gn.pose.isFinite &&
                grid.worldToCell(gn.pose.xM, gn.pose.yM)?.let { grid.stateAt(it.x, it.y) == GridCellState.FREE } == true
            ) {
                gn.pose
            } else {
                prior
            }
            refined.add(cand)
        }
        return refined
    }

    /**
     * Multi-frame active disambiguation relocalization.
     *
     * Given 2+ `(sweep, rawOdomPose)` observations taken across a small turn or translation,
     * collects top-K distinct candidate poses from EACH sweep, projects them into the final
     * observation's frame via odometry deltas, and scores every candidate jointly across ALL
     * sweeps. False symmetric/cluttered peaks collapse under multi-view geometry even when
     * the true pose was not ranked #1 on an individual frame.
     */
    fun relocalizeMultiFrame(
        observations: List<Pair<LidarSweep, Pose2D>>,
        grid: OccupancyGrid,
        maxRangeM: Double = grid.maxRangeM,
    ): RelocalizeResult {
        val startNs = System.nanoTime()
        if (observations.isEmpty()) {
            return RelocalizeResult(accepted = false, reason = "NO_OBSERVATIONS", elapsedMs = elapsedMs(startNs))
        }
        val (latestSweep, latestOdom) = observations.last()
        if (observations.size == 1 || !latestOdom.isFinite) {
            return relocalize(latestSweep, grid, maxRangeM)
        }

        val fields = fieldsFor(grid)
        val fineField = fields.fineField

        data class FrameEval(
            val beams: List<DeskewedBeam>,
            val dxBody: Double,
            val dyBody: Double,
            val dYaw: Double,
        )
        val frames = observations.mapNotNull { (sw, od) ->
            if (!sw.hasRanges || !od.isFinite) return@mapNotNull null
            val b = extractRelocBeams(sw, maxRangeM)
            if (b.size < config.minValidBins) return@mapNotNull null
            val dxW = od.xM - latestOdom.xM
            val dyW = od.yM - latestOdom.yM
            val c = cos(-latestOdom.yawRad)
            val s = sin(-latestOdom.yawRad)
            val dxBody = dxW * c - dyW * s
            val dyBody = dxW * s + dyW * c
            val dYaw = PoseMath.normalizeAngle(od.yawRad - latestOdom.yawRad)
            FrameEval(b, dxBody, dyBody, dYaw)
        }
        if (frames.isEmpty()) {
            return RelocalizeResult(accepted = false, reason = "TOO_FEW_BEAMS", elapsedMs = elapsedMs(startNs))
        }

        val seedPoses = mutableListOf<Pose2D>()
        val dedupPosM = 0.15
        val dedupYawRad = Math.toRadians(10.0)
        for ((sw, od) in observations) {
            if (!od.isFinite) continue
            val topCands = extractTopCandidates(sw, grid, maxRangeM, maxCandidates = 6)
            val dxW = latestOdom.xM - od.xM
            val dyW = latestOdom.yM - od.yM
            val c = cos(-od.yawRad)
            val s = sin(-od.yawRad)
            val dxB = dxW * c - dyW * s
            val dyB = dxW * s + dyW * c
            val dYaw = PoseMath.normalizeAngle(latestOdom.yawRad - od.yawRad)
            for (sp in topCands) {
                val projX = sp.xM + dxB * cos(sp.yawRad) - dyB * sin(sp.yawRad)
                val projY = sp.yM + dxB * sin(sp.yawRad) + dyB * cos(sp.yawRad)
                val projYaw = PoseMath.normalizeAngle(sp.yawRad + dYaw)
                val projected = Pose2D(projX, projY, projYaw)
                val duplicate = seedPoses.any { existing ->
                    PoseMath.distance(existing, projected) < dedupPosM &&
                        abs(PoseMath.angleDelta(existing.yawRad, projected.yawRad)) < dedupYawRad
                }
                if (!duplicate) seedPoses.add(projected)
            }
        }
        if (seedPoses.isEmpty()) {
            return RelocalizeResult(accepted = false, reason = "NO_CANDIDATE", elapsedMs = elapsedMs(startNs))
        }

        data class JointEval(val pose: Pose2D, val score: Double, val hit: Double)
        fun scoreJoint(cand: Pose2D): JointEval {
            var sumScore = 0.0
            var sumHit = 0.0
            for (fe in frames) {
                val fx = cand.xM + fe.dxBody * cos(cand.yawRad) - fe.dyBody * sin(cand.yawRad)
                val fy = cand.yM + fe.dxBody * sin(cand.yawRad) + fe.dyBody * cos(cand.yawRad)
                val fyaw = PoseMath.normalizeAngle(cand.yawRad + fe.dYaw)
                val (sc, ht) = evaluatePose(Pose2D(fx, fy, fyaw), fe.beams, grid, fineField)
                sumScore += sc
                sumHit += ht
            }
            return JointEval(cand, sumScore / frames.size, sumHit / frames.size)
        }
        val coarseEvaluated = seedPoses.map { scoreJoint(it) }.sortedByDescending { it.score }
        val evaluated = coarseEvaluated.mapIndexed { idx, je ->
            if (idx >= 4) {
                je
            } else {
                val gn = refiner.refine(je.pose, latestSweep, grid, ScanMatchLimits())
                if (gn.accepted) {
                    val refinedJoint = scoreJoint(gn.pose)
                    if (refinedJoint.score >= je.score) refinedJoint else je
                } else {
                    je
                }
            }
        }.sortedByDescending { it.score }

        val best = evaluated.first()
        val bestPose = best.pose
        val bestScore = best.score
        val bestHit = best.hit
        val scored = evaluated.map { it.pose to it.score }

        var rivalScore = 0.0
        for ((cand, sc) in scored) {
            if (PoseMath.distance(bestPose, cand) >= config.peakSeparationM ||
                abs(PoseMath.angleDelta(bestPose.yawRad, cand.yawRad)) >= config.peakSeparationRad
            ) {
                rivalScore = max(rivalScore, sc)
            }
        }
        val margin = bestScore - rivalScore
        val reason = when {
            bestScore < config.minAcceptScore -> "LOW_SCORE"
            bestHit < config.minHitFraction -> "LOW_HIT_FRACTION"
            rivalScore > 0.0 && margin < config.minAmbiguityMargin -> "AMBIGUOUS_SYMMETRY"
            else -> "OK"
        }
        return RelocalizeResult(
            accepted = reason == "OK",
            pose = bestPose,
            score = bestScore,
            secondBestScore = rivalScore,
            hitFraction = bestHit,
            reason = reason,
            elapsedMs = elapsedMs(startNs),
        )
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
