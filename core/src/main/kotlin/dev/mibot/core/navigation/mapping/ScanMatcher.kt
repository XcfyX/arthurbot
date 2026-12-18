package dev.mibot.core.navigation.mapping

/**
 * Replaceable pose refinement hook. Phase 1 ships only [IdentityScanMatcher]
 * (no refinement, pure odometry) and [NaiveScanMatcher] (bounded correlation
 * search) — no loop closure, no graph SLAM, no motion deskew.
 */
interface ScanMatcher {
    fun refine(
        prior: Pose2D,
        sweep: LidarSweep,
        grid: OccupancyGrid,
        limits: ScanMatchLimits = ScanMatchLimits(),
    ): PoseRefinement
}

data class ScanMatchLimits(
    /** Yaw candidates, radians, relative to the odometry prior. */
    val yawOffsetsRad: List<Double> = listOf(-3.0, -1.5, 0.0, 1.5, 3.0).map { Math.toRadians(it) },
    /** World-frame X/Y candidates, metres, relative to the prior. */
    val translationOffsetsM: List<Double> = listOf(-0.1, 0.0, 0.1),
    /** A candidate must beat the prior by at least this many points to be used. */
    val minAcceptGain: Double = 1.0,
    val minValidBins: Int = 8,
)

data class PoseRefinement(
    val pose: Pose2D,
    val score: Double,
    val priorScore: Double,
    val accepted: Boolean,
    /** Number of sweep endpoints that landed on known map cells during scoring. */
    val scoredEndpoints: Int = 0,
    /** True when the pose was recovered from a large wheel-slip jump via local Branch-and-Bound search. */
    val recoveredViaSlipSearch: Boolean = false,
) {
    /** Mean occupancy probability [0..1] across endpoints that landed on mapped cells, or NaN if none. */
    val meanHitProbability: Double
        get() = if (scoredEndpoints > 0 && score.isFinite()) score / scoredEndpoints else Double.NaN
}

/** No refinement: every sweep is mapped at the odometry pose. */
object IdentityScanMatcher : ScanMatcher {
    override fun refine(
        prior: Pose2D,
        sweep: LidarSweep,
        grid: OccupancyGrid,
        limits: ScanMatchLimits,
    ): PoseRefinement = PoseRefinement(prior, 0.0, 0.0, accepted = false)
}

/**
 * Bounded brute-force correlation matcher.
 *
 * Scores candidate poses by counting sweep endpoints that land on OCCUPIED
 * cells (+1), penalising endpoints on FREE cells (-0.25), and ignoring
 * UNKNOWN. The search is deliberately tiny (default 5 yaw × 3 × 3 translation
 * = 45 candidates over ≤90 rays) so a sweep costs nothing on the caller's
 * thread. It can only trim a few degrees / centimetres of odometry error; it
 * cannot recover a lost robot.
 */
class NaiveScanMatcher : ScanMatcher {

    override fun refine(
        prior: Pose2D,
        sweep: LidarSweep,
        grid: OccupancyGrid,
        limits: ScanMatchLimits,
    ): PoseRefinement {
        if (!sweep.hasRanges || sweep.validBins < limits.minValidBins || !prior.isFinite) {
            return PoseRefinement(prior, 0.0, 0.0, accepted = false)
        }
        val priorScore = score(prior, sweep, grid, limits)
        if (!priorScore.isFinite()) {
            return PoseRefinement(prior, priorScore, priorScore, accepted = false)
        }
        var bestPose = prior
        var bestScore = priorScore
        for (dy in limits.translationOffsetsM) {
            for (dx in limits.translationOffsetsM) {
                for (dYaw in limits.yawOffsetsRad) {
                    if (dx == 0.0 && dy == 0.0 && dYaw == 0.0) continue
                    val candidate = Pose2D(
                        prior.xM + dx,
                        prior.yM + dy,
                        PoseMath.normalizeAngle(prior.yawRad + dYaw),
                    )
                    val candidateScore = score(candidate, sweep, grid, limits)
                    if (candidateScore > bestScore) {
                        bestScore = candidateScore
                        bestPose = candidate
                    }
                }
            }
        }
        val accepted = bestScore >= priorScore + limits.minAcceptGain
        return PoseRefinement(
            pose = if (accepted) bestPose else prior,
            score = bestScore,
            priorScore = priorScore,
            accepted = accepted,
        )
    }

    /** -Infinity when fewer than [ScanMatchLimits.minValidBins] endpoints score. */
    fun score(pose: Pose2D, sweep: LidarSweep, grid: OccupancyGrid, limits: ScanMatchLimits): Double {
        val ranges = sweep.rangesM ?: return Double.NEGATIVE_INFINITY
        var scored = 0
        var total = 0.0
        for (bin in ranges.indices) {
            val range = ranges[bin]
            if (!range.isFinite() || range <= 0.0 || range > grid.maxRangeM) continue
            val bearing = sweep.bearingRad(bin)
            val world = PoseMath.robotToWorld(
                pose, range * kotlin.math.cos(bearing), range * kotlin.math.sin(bearing),
            )
            val cell = grid.worldToCell(world.first, world.second) ?: continue
            total += when (grid.stateAt(cell.x, cell.y)) {
                GridCellState.OCCUPIED -> 1.0
                GridCellState.FREE -> -0.25
                GridCellState.UNKNOWN -> 0.0
            }
            scored++
        }
        return if (scored < limits.minValidBins) Double.NEGATIVE_INFINITY else total
    }
}
