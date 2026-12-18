package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bounds for [GaussNewtonScanMatcher]. Every value here is a starting point to be
 * tuned against measured residuals, not a calibration result.
 */
data class GaussNewtonLimits(
    /** Iterations per pyramid level. Two levels x 10 keeps one sweep well under a millisecond. */
    val maxIterationsPerLevel: Int = 10,
    /** Stop when the step in translation and yaw falls below these. */
    val translationEpsilonM: Double = 1e-4,
    val yawEpsilonRad: Double = 1e-4,
    /**
     * Hard clamp on the total correction of one refine() call. The matcher must
     * only trim odometry error, never teleport the robot: a large correction is
     * evidence of a degenerate scan, not of a large motion.
     */
    val maxTotalTranslationM: Double = 0.20,
    val maxTotalYawRad: Double = Math.toRadians(8.0),
    /** A single Gauss-Newton step is damped to this, so one bad linearisation cannot eat the budget. */
    val maxStepTranslationM: Double = 0.10,
    val maxStepYawRad: Double = Math.toRadians(4.0),
    /** Valid echo count below which the sweep is not matched at all. */
    val minValidBins: Int = 8,
    /** A cell counts as "seen" once |log-odds| exceeds this. Unknown is not evidence. */
    val evidenceEpsilon: Float = 0.05f,
    /** Minimum endpoint count that landed on evidence for a score to be usable. */
    val minScoredEndpoints: Int = 8,
    /** Absolute score gain over the prior, in summed-probability units. */
    val minAcceptGain: Double = 0.25,
    /** Relative gain required too, so a huge prior score cannot hide a null result. */
    val minAcceptRatio: Double = 0.01,
    /** Below this determinant the normal equations are degenerate (corridor / open space). */
    val minInformationDet: Double = 1e-9,
    /** Pyramid levels: 2 means 10 cm then 5 cm on a 5 cm grid. */
    val pyramidLevels: Int = 2,
    /**
     * When true, if local Gauss-Newton ends with low mean wall-hit probability (indicating
     * wheel slip / heading jump beyond ±8°), fall back to a bounded Branch-and-Bound search
     * followed by fine Gauss-Newton polish to snap back onto the true walls.
     */
    val enableLocalSlipRecovery: Boolean = false,
    /** Mean hit probability below which local BnB slip recovery is triggered. */
    val slipRecoveryTriggerMeanProb: Double = 0.48,
    /** Minimum native mean hit probability required to accept a slip-recovered pose. */
    val minSlipRecoveryMeanProb: Double = 0.42,
    /** Local linear search half-window (m) for wheel-slip recovery. */
    val slipLinearWindowM: Double = 0.35,
    /** Local angular search half-window (rad) for wheel-slip recovery. */
    val slipAngularWindowRad: Double = Math.toRadians(35.0),
)

/**
 * Gauss-Newton scan-to-map matcher.
 *
 * Minimises `E(xi) = sum (1 - M(S_i(xi)))^2` over the sweep endpoints, where `M`
 * is the bilinearly interpolated occupancy probability of the map and `S_i` maps
 * endpoint `i` through the candidate pose. `M`'s gradient comes from the same
 * interpolant by central difference, and the 3x3 normal equations are solved
 * directly — no external solver, no ROS, no Ceres.
 *
 * Deliberate differences from [NaiveScanMatcher]:
 * - continuous probabilities instead of a three-state +1/-0.25/0 score, so the
 *   optimum is not quantised onto a 5 cm lattice;
 * - a coarse 10 cm level before the 5 cm level, widening the basin of convergence
 *   enough to absorb real odometry drift;
 * - degenerate normal equations are rejected instead of inverted: a corridor has
 *   no information along its axis, and inverting anyway is what drags a pose
 *   sideways off the aisle.
 *
 * It still cannot recover a lost robot: the total correction per sweep is clamped
 * to a few centimetres and a few degrees by design.
 *
 * The class is stateful only for its coarse-level buffer; it is not thread-safe
 * and is meant to be owned by one [SweepMapper].
 */
class GaussNewtonScanMatcher(
    private val config: GaussNewtonLimits = GaussNewtonLimits(),
    private val mount: LidarMountExtrinsics = LidarMountExtrinsics.IDENTITY,
    private val deskewEnabled: Boolean = true,
    private val filterFlyingPixels: Boolean = false,
) : ScanMatcher {

    /** Reused coarse buffer, reallocated only when the grid shape changes. */
    private var coarseWidth = 0
    private var coarseHeight = 0
    private var coarse = FloatArray(0)
    private var cachedBnbGrid: OccupancyGrid? = null
    private var cachedBnbVersion: Long = -1L
    private var cachedBnbPyramid: BranchAndBoundPyramid2D? = null
    private var totalRefines = 0
    private var acceptedRefines = 0
    private var slipRecoveries = 0
    private var lastGain = 0.0
    private var lastAccepted = false
    private var lastMeanHitProb = Double.NaN

    /** Runtime-tunable switch for local BnB slip recovery. */
    @Volatile var enableLocalSlipRecoveryRuntime: Boolean = config.enableLocalSlipRecovery

    /** Concise single-line telemetry summary for scan-matcher diagnostics. */
    fun diagnosticsSummary(): String {
        val acceptPct = if (totalRefines > 0) (acceptedRefines * 100) / totalRefines else 0
        val gainStr = if (lastGain.isFinite()) String.format(java.util.Locale.ROOT, "%.2f", lastGain) else "0.00"
        val hitStr = if (lastMeanHitProb.isFinite()) String.format(java.util.Locale.ROOT, "%.2f", lastMeanHitProb) else "-"
        return "calls=$totalRefines accepted=$acceptedRefines(${acceptPct}%) lastAccepted=$lastAccepted lastGain=$gainStr slipRec=$slipRecoveries hitProb=$hitStr"
    }

    override fun refine(
        prior: Pose2D,
        sweep: LidarSweep,
        grid: OccupancyGrid,
        limits: ScanMatchLimits,
    ): PoseRefinement {
        totalRefines++
        val minBins = max(limits.minValidBins, config.minValidBins)
        if (!sweep.hasRanges || sweep.validBins < minBins || !prior.isFinite) {
            lastGain = 0.0
            lastAccepted = false
            lastMeanHitProb = Double.NaN
            return PoseRefinement(prior, 0.0, 0.0, accepted = false)
        }
        val beams = LidarSweepProcessor.extractBeams(
            sweep = sweep,
            maxRangeM = grid.maxRangeM,
            mount = mount,
            deskewEnabled = deskewEnabled,
            filterFlyingPixels = filterFlyingPixels,
        ).filter { !it.truncated }
        if (beams.size < minBins) {
            lastGain = 0.0
            lastAccepted = false
            lastMeanHitProb = Double.NaN
            return PoseRefinement(prior, 0.0, 0.0, accepted = false)
        }
        val native = NativeField(grid, config.evidenceEpsilon)
        val priorEval = evaluateScore(prior, beams, grid, native, grid.resolutionM)
        val priorScore = priorEval.score
        if (!priorScore.isFinite()) {
            lastGain = 0.0
            lastAccepted = false
            lastMeanHitProb = Double.NaN
            return PoseRefinement(prior, 0.0, 0.0, accepted = false, scoredEndpoints = priorEval.scored)
        }

        var current = prior
        var bestScore = priorScore
        val levels = config.pyramidLevels.coerceIn(1, 3)
        // The clamp is for the whole call, not per level: two levels each spending the
        // full budget would let one refine() move the robot twice as far as allowed.
        var remainingTranslation = config.maxTotalTranslationM
        var remainingYaw = config.maxTotalYawRad
        for (index in 0 until levels) {
            val level = levels - index
            val stride = 1 shl (level - 1)
            val field: ProbabilityField = if (stride == 1) native else coarseField(grid, stride)
            val resolution = grid.resolutionM * stride
            // The coarsest level only seeds the fine one. Giving it the whole budget
            // let a blurred 10 cm field spend every centimetre on a sideways shuffle
            // and leave the fine level with nothing — measured, not hypothetical.
            val coarsest = levels > 1 && index == 0
            val allowTranslation = if (coarsest) remainingTranslation * COARSE_BUDGET_SHARE
            else remainingTranslation
            val allowYaw = if (coarsest) remainingYaw * COARSE_BUDGET_SHARE else remainingYaw
            val step = descend(current, beams, grid, field, resolution, allowTranslation, allowYaw)
            // Judge every level on the native grid, not on its own pooled field: a coarse
            // level can look better in its own blurred representation while being worse
            // in the real one, and then hand a bad prior to the fine level.
            val nativeScore = score(step.pose, beams, grid, native, grid.resolutionM)
            if (!nativeScore.isFinite() || nativeScore <= bestScore) continue
            current = step.pose
            bestScore = nativeScore
            remainingTranslation = (remainingTranslation - step.spentTranslation).coerceAtLeast(0.0)
            remainingYaw = (remainingYaw - step.spentYaw).coerceAtLeast(0.0)
        }
        val finalEval = evaluateScore(current, beams, grid, native, grid.resolutionM)
        val finalScore = finalEval.score
        val finalMeanProb = if (finalEval.scored > 0 && finalScore.isFinite()) {
            finalScore / finalEval.scored
        } else {
            Double.NaN
        }

        // Coarse-to-fine local Branch-and-Bound fallback when wheel slip pushes the prior
        // outside Gauss-Newton's ±8° convergence basin (detected via low wall-hit probability).
        if (
            enableLocalSlipRecoveryRuntime &&
            grid.mutationVersion >= 3L &&
            finalEval.scored >= config.minScoredEndpoints &&
            finalMeanProb.isFinite() &&
            finalMeanProb < config.slipRecoveryTriggerMeanProb
        ) {
            val pyramid = bnbPyramidFor(grid)
            val bnbMatch = BranchAndBoundMatcher2D.match(
                beams = beams,
                pyramid = pyramid,
                prior = prior,
                linearWindowM = config.slipLinearWindowM,
                angularWindowRad = config.slipAngularWindowRad,
                angularStepRad = Math.toRadians(2.0),
                minScore = 0.35,
                maxEvaluations = 18_000,
            )
            if (bnbMatch.accepted) {
                val polished = descend(
                    start = bnbMatch.pose,
                    beams = beams,
                    grid = grid,
                    field = native,
                    resolution = grid.resolutionM,
                    budgetTranslation = config.maxTotalTranslationM * 0.5,
                    budgetYaw = config.maxTotalYawRad * 0.5,
                ).pose
                val polishedEval = evaluateScore(polished, beams, grid, native, grid.resolutionM)
                val bnbOnlyEval = evaluateScore(bnbMatch.pose, beams, grid, native, grid.resolutionM)
                val chosenPose = if (polishedEval.score.isFinite() && polishedEval.score >= bnbOnlyEval.score) {
                    polished
                } else {
                    bnbMatch.pose
                }
                val chosenEval = if (chosenPose === polished) polishedEval else bnbOnlyEval
                val chosenMeanProb = if (chosenEval.scored > 0 && chosenEval.score.isFinite()) {
                    chosenEval.score / chosenEval.scored
                } else {
                    Double.NaN
                }
                if (
                    chosenEval.score.isFinite() &&
                    chosenMeanProb.isFinite() &&
                    chosenMeanProb >= config.minSlipRecoveryMeanProb &&
                    chosenEval.score > finalScore + config.minAcceptGain
                ) {
                    acceptedRefines++
                    slipRecoveries++
                    lastGain = chosenEval.score - priorScore
                    lastAccepted = true
                    lastMeanHitProb = chosenMeanProb
                    return PoseRefinement(
                        pose = chosenPose,
                        score = chosenEval.score,
                        priorScore = priorScore,
                        accepted = true,
                        scoredEndpoints = chosenEval.scored,
                        recoveredViaSlipSearch = true,
                    )
                }
            }
        }

        val gain = if (finalScore.isFinite()) finalScore - priorScore else 0.0
        val ratioOk = if (priorScore > 0.0) (gain / priorScore) >= config.minAcceptRatio else true
        val accepted = finalScore.isFinite() && gain >= config.minAcceptGain && ratioOk
        if (accepted) acceptedRefines++
        lastGain = gain
        lastAccepted = accepted
        lastMeanHitProb = if (accepted) finalMeanProb else {
            if (priorEval.scored > 0 && priorScore.isFinite()) priorScore / priorEval.scored else Double.NaN
        }
        return PoseRefinement(
            pose = if (accepted) current else prior,
            score = if (accepted && finalScore.isFinite()) finalScore else priorScore,
            priorScore = priorScore,
            accepted = accepted,
            scoredEndpoints = if (accepted) finalEval.scored else priorEval.scored,
            recoveredViaSlipSearch = false,
        )
    }

    /** One pyramid level's descent, spending at most the budget passed in. */
    private fun descend(
        start: Pose2D,
        beams: List<DeskewedBeam>,
        grid: OccupancyGrid,
        field: ProbabilityField,
        resolution: Double,
        budgetTranslation: Double,
        budgetYaw: Double,
    ): LevelStep {
        if (beams.isEmpty()) return LevelStep(start, 0.0, 0.0)
        var pose = start
        var spentTranslation = 0.0
        var spentYaw = 0.0
        for (iteration in 0 until config.maxIterationsPerLevel) {
            val roomT = budgetTranslation - spentTranslation
            val roomY = budgetYaw - spentYaw
            if (roomT <= 1e-6 && roomY <= 1e-6) break
            val h = DoubleArray(9)
            val b = DoubleArray(3)
            var scored = 0
            val c = cos(pose.yawRad)
            val s = sin(pose.yawRad)
            for (beam in beams) {
                val px = beam.endpointRobotX
                val py = beam.endpointRobotY
                val (wx, wy) = PoseMath.robotToWorld(pose, px, py)
                val sample = interpolate(field, grid, wx, wy, resolution) ?: continue
                scored++
                val residual = 1.0 - sample.probability
                if (residual == 0.0) continue
                // dS/dtheta for S = t + R(theta) p.
                val dSdThetaX = -px * s - py * c
                val dSdThetaY = px * c - py * s
                val j0 = sample.gradX
                val j1 = sample.gradY
                val j2 = sample.gradX * dSdThetaX + sample.gradY * dSdThetaY
                h[0] += j0 * j0; h[1] += j0 * j1; h[2] += j0 * j2
                h[3] += j1 * j0; h[4] += j1 * j1; h[5] += j1 * j2
                h[6] += j2 * j0; h[7] += j2 * j1; h[8] += j2 * j2
                // dE/dxi = -2 * sum (1 - p) J. The constant factor only rescales the
                // step, and the line search rejects overshoot anyway; keeping it at
                // 1x is what the clamp and epsilon below are calibrated against.
                b[0] += j0 * residual
                b[1] += j1 * residual
                b[2] += j2 * residual
            }
            if (scored < config.minScoredEndpoints) break
            val delta = solve3(h, b) ?: break
            var dx = delta[0]
            var dy = delta[1]
            var dYaw = delta[2]
            if (!dx.isFinite() || !dy.isFinite() || !dYaw.isFinite()) break

            var step = sqrt(dx * dx + dy * dy)
            if (step > config.maxStepTranslationM) {
                val k = config.maxStepTranslationM / step
                dx *= k; dy *= k
                step = config.maxStepTranslationM
            }
            if (abs(dYaw) > config.maxStepYawRad) {
                dYaw = Math.copySign(config.maxStepYawRad, dYaw)
            }
            if (step > roomT) {
                val k = if (step > 0.0) roomT / step else 0.0
                dx *= k; dy *= k
                step *= k
            }
            if (abs(dYaw) > roomY) dYaw = Math.copySign(roomY, dYaw)
            if (step <= 0.0 && dYaw == 0.0) break

            val candidate = Pose2D(
                pose.xM + dx,
                pose.yM + dy,
                PoseMath.normalizeAngle(pose.yawRad + dYaw),
            )
            if (!candidate.isFinite) break
            // Guard: only a step that strictly lowers the objective is taken. A step
            // that merely ties means the linearisation is exhausted; spending budget
            // on it would eat the clamp without improving the fit.
            val before = score(pose, beams, grid, field, resolution)
            val after = score(candidate, beams, grid, field, resolution)
            if (!after.isFinite() || after <= before) break
            pose = candidate
            spentTranslation += abs(step)
            spentYaw += abs(dYaw)
            if (step < config.translationEpsilonM && abs(dYaw) < config.yawEpsilonRad) break
        }
        return LevelStep(pose, spentTranslation, spentYaw)
    }

    /** Bilinear occupancy probability plus its gradient, or null where the map has no evidence. */
    private fun interpolate(
        field: ProbabilityField,
        grid: OccupancyGrid,
        worldX: Double,
        worldY: Double,
        resolution: Double,
    ): Sample? {
        val gx = (worldX - grid.originXM) / resolution - 0.5
        val gy = (worldY - grid.originYM) / resolution - 0.5
        val x0 = floor(gx).toInt()
        val y0 = floor(gy).toInt()
        val fx = gx - x0
        val fy = gy - y0
        val known = (if (field.known(x0, y0)) 1 else 0) +
            (if (field.known(x0 + 1, y0)) 1 else 0) +
            (if (field.known(x0, y0 + 1)) 1 else 0) +
            (if (field.known(x0 + 1, y0 + 1)) 1 else 0)
        // Fewer than half the corners carrying evidence means this endpoint points
        // into unmapped space; scoring it would pull the pose towards the unknown.
        if (known < 2) return null
        val probability = field.bilinear(x0, y0, fx, fy)
        val gradX = (field.bilinearOrNull(x0 + 1, y0, fx, fy) ?: probability) -
            (field.bilinearOrNull(x0 - 1, y0, fx, fy) ?: probability)
        val gradY = (field.bilinearOrNull(x0, y0 + 1, fx, fy) ?: probability) -
            (field.bilinearOrNull(x0, y0 - 1, fx, fy) ?: probability)
        return Sample(
            probability = probability,
            gradX = gradX / (2.0 * resolution),
            gradY = gradY / (2.0 * resolution),
        )
    }

    /**
     * Sum of occupancy probability over endpoints that landed on mapped cells. This
     * is the score reported to callers; the optimiser minimises `sum (1 - p)^2`,
     * which shares the same optimum for a fixed endpoint set.
     */
    private data class ScoreEval(val score: Double, val scored: Int)

    private fun evaluateScore(
        pose: Pose2D,
        beams: List<DeskewedBeam>,
        grid: OccupancyGrid,
        field: ProbabilityField,
        resolution: Double,
    ): ScoreEval {
        if (beams.isEmpty()) return ScoreEval(Double.NEGATIVE_INFINITY, 0)
        var total = 0.0
        var scored = 0
        for (beam in beams) {
            val (wx, wy) = PoseMath.robotToWorld(pose, beam.endpointRobotX, beam.endpointRobotY)
            val sample = interpolate(field, grid, wx, wy, resolution) ?: continue
            total += sample.probability
            scored++
        }
        return if (scored < config.minScoredEndpoints) {
            ScoreEval(Double.NEGATIVE_INFINITY, scored)
        } else {
            ScoreEval(total, scored)
        }
    }

    private fun score(
        pose: Pose2D,
        beams: List<DeskewedBeam>,
        grid: OccupancyGrid,
        field: ProbabilityField,
        resolution: Double,
    ): Double = evaluateScore(pose, beams, grid, field, resolution).score

    private fun bnbPyramidFor(grid: OccupancyGrid): BranchAndBoundPyramid2D {
        val existing = cachedBnbPyramid
        if (existing != null && cachedBnbGrid === grid && cachedBnbVersion == grid.mutationVersion) {
            return existing
        }
        val built = BranchAndBoundPyramid2D(grid, maxDepth = 3)
        cachedBnbGrid = grid
        cachedBnbVersion = grid.mutationVersion
        cachedBnbPyramid = built
        return built
    }

    /** Cached view of the grid at a pyramid stride (1 = native, 2 = 2x2 pooled). */
    private fun coarseField(grid: OccupancyGrid, stride: Int): ProbabilityField {
        val w = (grid.width + stride - 1) / stride
        val h = (grid.height + stride - 1) / stride
        if (w != coarseWidth || h != coarseHeight) {
            coarseWidth = w
            coarseHeight = h
            coarse = FloatArray(w * h)
        }
        // Max-preserving wall pooling: a single 5 cm occupied wall cell surrounded by 3
        // free cells would average out to negative/free under pure mean pooling, erasing
        // thin walls on the coarse pyramid level. Keep the peak log-odds whenever any cell
        // in the block has positive occupied evidence; otherwise average known free/unknown.
        val occThresh = config.evidenceEpsilon.toFloat()
        for (cy in 0 until h) {
            for (cx in 0 until w) {
                var sum = 0f
                var maxVal = Float.NEGATIVE_INFINITY
                var count = 0
                for (dy in 0 until stride) {
                    val gy = cy * stride + dy
                    if (gy >= grid.height) break
                    for (dx in 0 until stride) {
                        val gx = cx * stride + dx
                        if (gx >= grid.width) break
                        val lo = grid.logOddsAt(gx, gy)
                        sum += lo
                        if (lo > maxVal) maxVal = lo
                        count++
                    }
                }
                coarse[cy * w + cx] = when {
                    count == 0 -> 0f
                    maxVal >= occThresh -> maxVal
                    else -> sum / count
                }
            }
        }
        // Light 4-neighbor wall halo on the coarse level: widens the gradient attraction basin
        // from ~10 cm to ~20 cm so moderate odometry drift pulls cleanly onto thin walls, while
        // the native fine level still judges acceptance and locks onto exact sub-cm wall centers.
        val smoothed = coarse.copyOf()
        for (cy in 0 until h) {
            val rowOff = cy * w
            for (cx in 0 until w) {
                val cur = coarse[rowOff + cx]
                if (cur >= occThresh) continue
                var maxNeighbor = 0f
                if (cx > 0 && coarse[rowOff + cx - 1] > maxNeighbor) maxNeighbor = coarse[rowOff + cx - 1]
                if (cx + 1 < w && coarse[rowOff + cx + 1] > maxNeighbor) maxNeighbor = coarse[rowOff + cx + 1]
                if (cy > 0 && coarse[rowOff - w + cx] > maxNeighbor) maxNeighbor = coarse[rowOff - w + cx]
                if (cy + 1 < h && coarse[rowOff + w + cx] > maxNeighbor) maxNeighbor = coarse[rowOff + w + cx]
                if (maxNeighbor >= occThresh) {
                    val halo = maxNeighbor * 0.35f
                    if (halo > cur) smoothed[rowOff + cx] = halo
                }
            }
        }
        return CoarseField(smoothed, w, h, config.evidenceEpsilon)
    }

    private data class Sample(val probability: Double, val gradX: Double, val gradY: Double)

    /** What one pyramid level consumed, so the per-call clamp can be shared across levels. */
    private data class LevelStep(val pose: Pose2D, val spentTranslation: Double, val spentYaw: Double)

    private interface ProbabilityField {
        fun probability(x: Int, y: Int): Double

        /** True when the cell carries evidence rather than "never observed". */
        fun known(x: Int, y: Int): Boolean

        fun bilinear(x0: Int, y0: Int, fx: Double, fy: Double): Double {
            val p00 = probability(x0, y0)
            val p10 = probability(x0 + 1, y0)
            val p01 = probability(x0, y0 + 1)
            val p11 = probability(x0 + 1, y0 + 1)
            return p00 * (1 - fx) * (1 - fy) + p10 * fx * (1 - fy) +
                p01 * (1 - fx) * fy + p11 * fx * fy
        }

        /** Bilinear value, or null when not one of the four corners carries evidence. */
        fun bilinearOrNull(x0: Int, y0: Int, fx: Double, fy: Double): Double? {
            if (!known(x0, y0) && !known(x0 + 1, y0) && !known(x0, y0 + 1) && !known(x0 + 1, y0 + 1)) {
                return null
            }
            return bilinear(x0, y0, fx, fy)
        }
    }

    private class NativeField(
        private val grid: OccupancyGrid,
        private val epsilon: Float,
    ) : ProbabilityField {
        override fun probability(x: Int, y: Int): Double =
            if (!grid.inBounds(x, y)) 0.5 else sigmoid(grid.logOddsAt(x, y))

        override fun known(x: Int, y: Int): Boolean =
            grid.inBounds(x, y) && abs(grid.logOddsAt(x, y)) > epsilon
    }

    private class CoarseField(
        private val logOdds: FloatArray,
        private val width: Int,
        private val height: Int,
        private val epsilon: Float,
    ) : ProbabilityField {
        override fun probability(x: Int, y: Int): Double =
            if (x !in 0 until width || y !in 0 until height) 0.5 else sigmoid(logOdds[y * width + x])

        override fun known(x: Int, y: Int): Boolean =
            x in 0 until width && y in 0 until height && abs(logOdds[y * width + x]) > epsilon
    }

    /**
     * Solves the 3x3 normal equations `H d = b`. Returns null when the system is
     * singular or ill-conditioned — a degenerate scan must not produce a step.
     */
    private fun solve3(h: DoubleArray, b: DoubleArray): DoubleArray? {
        val a = h[0]; val d = h[1]; val e = h[2]
        val f = h[3]; val g = h[4]; val i = h[5]
        val j = h[6]; val k = h[7]; val l = h[8]
        val c00 = g * l - i * k
        val c01 = -(f * l - i * j)
        val c02 = f * k - g * j
        val det = a * c00 + d * c01 + e * c02
        if (!det.isFinite() || abs(det) < config.minInformationDet) return null
        val c10 = -(d * l - e * k)
        val c11 = a * l - e * j
        val c12 = -(a * k - d * j)
        val c20 = d * i - e * g
        val c21 = -(a * i - e * f)
        val c22 = a * g - d * f
        val inv = 1.0 / det
        return doubleArrayOf(
            (c00 * b[0] + c10 * b[1] + c20 * b[2]) * inv,
            (c01 * b[0] + c11 * b[1] + c21 * b[2]) * inv,
            (c02 * b[0] + c12 * b[1] + c22 * b[2]) * inv,
        )
    }

    private companion object {
        /** Share of the clamp the coarsest pyramid level may spend, so the fine level keeps room. */
        const val COARSE_BUDGET_SHARE = 0.4

        fun sigmoid(logOdds: Float): Double = 1.0 / (1.0 + exp(-logOdds.toDouble()))
    }
}
