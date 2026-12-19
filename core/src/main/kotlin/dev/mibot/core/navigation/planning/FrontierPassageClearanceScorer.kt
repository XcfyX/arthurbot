package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Passage-width and information-gain composite frontier scorer tuned for ArthurBot's
 * 20x15 cm 4-wheel differential drive chassis. Prefers open doorways / wide corridors
 * over narrow chair-leg or desk-gap slivers while preserving all safety inflation rules.
 */
data class PassageScorerConfig(
    /** Differential chassis width (0.15 m) plus bilateral safety clearance. */
    val minComfortableCorridorM: Double = 0.36,
    /** Corridor width considered wide open (saturates width bonus). */
    val idealCorridorM: Double = 0.85,
    /** Probe ray reach per direction when estimating local passage width. */
    val maxProbeRadiusM: Double = 1.0,
    /** Weight on informationGain * normalized passage width. */
    val gainClearanceWeight: Double = 0.25,
    /** Penalty applied when local minimum corridor width is tighter than [minComfortableCorridorM]. */
    val tightPassagePenalty: Double = 2.5,
)

data class ScoredFrontierCandidate(
    val cluster: FrontierCluster,
    val minCorridorWidthM: Double,
    val meanClearanceM: Double,
    val tightPassage: Boolean,
    val compositeScore: Double,
)

object FrontierPassageClearanceScorer {

    // 4 opposing axis pairs (0°/180°, 45°/225°, 90°/270°, 135°/315°) to measure corridor width.
    private val AXIS_ANGLES_RAD = doubleArrayOf(
        0.0,
        Math.PI / 4.0,
        Math.PI / 2.0,
        3.0 * Math.PI / 4.0,
    )

    fun evaluateCluster(
        grid: OccupancyGrid,
        cluster: FrontierCluster,
        config: PassageScorerConfig = PassageScorerConfig(),
    ): ScoredFrontierCandidate {
        val (minWidthM, meanClearM) = measurePassageWidth(
            grid = grid,
            cx = cluster.targetCell.x,
            cy = cluster.targetCell.y,
            maxProbeRadiusM = config.maxProbeRadiusM,
        )
        val idealM = config.idealCorridorM.takeIf { it.isFinite() && it > 0.0 }
        val widthNorm = if (idealM != null) {
            (minWidthM / idealM).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        val minComfortM = config.minComfortableCorridorM.takeIf { it.isFinite() && it >= 0.0 } ?: 0.36
        val gainWeight = config.gainClearanceWeight.takeIf { it.isFinite() && it >= 0.0 } ?: 0.25
        val tightPen = config.tightPassagePenalty.takeIf { it.isFinite() && it >= 0.0 } ?: 2.5

        val tight = minWidthM < minComfortM
        val bonus = gainWeight * cluster.informationGain.coerceAtLeast(0) * widthNorm
        val penalty = if (tight) tightPen else 0.0
        val composite = if (cluster.score.isFinite()) {
            cluster.score + bonus - penalty
        } else {
            Double.NEGATIVE_INFINITY
        }
        return ScoredFrontierCandidate(
            cluster = cluster,
            minCorridorWidthM = minWidthM,
            meanClearanceM = meanClearM,
            tightPassage = tight,
            compositeScore = composite,
        )
    }

    /** Ranks reachable frontier clusters by composite (information gain + passage width) score descending. */
    fun rank(
        grid: OccupancyGrid,
        clusters: List<FrontierCluster>,
        config: PassageScorerConfig = PassageScorerConfig(),
    ): List<ScoredFrontierCandidate> = clusters
        .filter { it.reachable && it.score.isFinite() }
        .map { evaluateCluster(grid, it, config) }
        .sortedByDescending { it.compositeScore }

    /** Measures minimum opposing-axis corridor width and mean radial clearance around `(cx, cy)`. */
    fun measurePassageWidth(
        grid: OccupancyGrid,
        cx: Int,
        cy: Int,
        maxProbeRadiusM: Double = 1.0,
    ): Pair<Double, Double> {
        val resM = grid.resolutionM
        if (!resM.isFinite() || resM <= 0.0 || !maxProbeRadiusM.isFinite() || maxProbeRadiusM <= 0.0) {
            return 0.0 to 0.0
        }
        if (cx !in 0 until grid.width || cy !in 0 until grid.height) {
            return 0.0 to 0.0
        }
        if (grid.stateAt(cx, cy) == GridCellState.OCCUPIED) {
            return 0.0 to 0.0
        }
        val maxSteps = (maxProbeRadiusM / resM).roundToInt().coerceAtLeast(1)
        var minCorridor = Double.POSITIVE_INFINITY
        var totalRayDist = 0.0
        for (theta in AXIS_ANGLES_RAD) {
            val dPos = rayClearanceM(grid, cx, cy, cos(theta), sin(theta), maxSteps, resM)
            val dNeg = rayClearanceM(grid, cx, cy, -cos(theta), -sin(theta), maxSteps, resM)
            val corridor = dPos + dNeg
            minCorridor = min(minCorridor, corridor)
            totalRayDist += dPos + dNeg
        }
        val safeMin = if (minCorridor.isFinite()) minCorridor else 0.0
        val meanClear = totalRayDist / (AXIS_ANGLES_RAD.size * 2.0)
        return safeMin to meanClear
    }

    private fun rayClearanceM(
        grid: OccupancyGrid,
        cx: Int,
        cy: Int,
        dx: Double,
        dy: Double,
        maxSteps: Int,
        resM: Double,
    ): Double {
        var clearSteps = 0
        for (step in 1..maxSteps) {
            val gx = cx + (dx * step).roundToInt()
            val gy = cy + (dy * step).roundToInt()
            if (gx !in 0 until grid.width || gy !in 0 until grid.height) break
            if (grid.stateAt(gx, gy) == GridCellState.OCCUPIED) break
            clearSteps = step
        }
        return clearSteps * resM
    }

    fun diagnosticsSummary(ranked: List<ScoredFrontierCandidate>): String {
        val best = ranked.firstOrNull() ?: return "candidates=0 best=none"
        val tightCount = ranked.count { it.tightPassage }
        return String.format(
            Locale.ROOT,
            "candidates=%d tight=%d bestId=%d width=%.2fm gain=%d score=%.2f",
            ranked.size,
            tightCount,
            best.cluster.clusterId,
            best.minCorridorWidthM,
            best.cluster.informationGain,
            best.compositeScore,
        )
    }
}
