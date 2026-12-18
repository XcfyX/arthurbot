package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Gimbal-compensated visual place prior (from XFeat LiteRT or illumination-invariant
 * gradient descriptor). When the camera phone sits on a yaw-only gimbal (±90°),
 * [cameraYawRad] must have [gimbalYawRad] subtracted to recover the true chassis heading.
 */
data class VisualPlacePrior(
    val xM: Double,
    val yM: Double,
    val cameraYawRad: Double,
    val gimbalYawRad: Double = 0.0,
    val confidence: Double = 0.0,
) {
    /** True chassis pose in map frame after compensating for gimbal yaw offset. */
    fun toChassisPose(): Pose2D = Pose2D(
        xM = xM,
        yM = yM,
        yawRad = PoseMath.normalizeAngle(cameraYawRad - gimbalYawRad),
    )
}

/** One deskewed sweep paired with its local odometry pose at capture time. */
data class TimedDeskewedSweep(
    val odomPose: Pose2D,
    val beams: List<DeskewedBeam>,
    val timestampMs: Long,
)

/**
 * Multi-frame Branch-and-Bound structural relocalizer (sticker-free indoor localization).
 *
 * 1. Fuses 2..5 recent deskewed sweeps into the latest sweep's chassis frame using
 *    short-horizon odometry deltas, densifying the 90-bin FM1828 scan to 180..360 points.
 * 2. Matches against the high-persistence structural wall grid (ignoring temporary clutter).
 * 3. When a [VisualPlacePrior] (XFeat / gradient descriptor with gimbal yaw compensation)
 *    is available, runs a tight Branch-and-Bound verification window around the visual prior
 *    first (~5 ms); otherwise runs full-map Branch-and-Bound search + Gauss-Newton refinement.
 */
class MultiFrameBranchAndBoundRelocalizer(
    private val minFusedBeams: Int = 18,
    private val minAcceptScore: Double = 0.50,
    /** Minimum margin between best and distinct second-best peak to reject 180° symmetric corridors. */
    private val minAmbiguityMargin: Double = 0.04,
) {
    private var cachedGrid: OccupancyGrid? = null
    private var cachedVersion: Long = -1L
    private var cachedPyramid: BranchAndBoundPyramid2D? = null

    /**
     * Transforms [sweeps] into the coordinate frame of `sweeps.last()`, producing a
     * denser beam set for robust 90-bin relocalization.
     */
    fun fuseSweepsToLatestFrame(sweeps: List<TimedDeskewedSweep>, maxBeams: Int = 360): List<DeskewedBeam> {
        if (sweeps.isEmpty()) return emptyList()
        val refPose = sweeps.last().odomPose
        if (!refPose.isFinite) return sweeps.last().beams
        val invRef = PoseMath.inverse(refPose)
        val out = ArrayList<DeskewedBeam>(min(maxBeams, sweeps.size * 90))
        for (item in sweeps) {
            if (!item.odomPose.isFinite) continue
            val rel = PoseMath.compose(invRef, item.odomPose)
            val c = cos(rel.yawRad)
            val s = sin(rel.yawRad)
            for (b in item.beams) {
                if (b.truncated) continue
                val ox = rel.xM + c * b.originRobotX - s * b.originRobotY
                val oy = rel.yM + s * b.originRobotX + c * b.originRobotY
                val ex = rel.xM + c * b.endpointRobotX - s * b.endpointRobotY
                val ey = rel.yM + s * b.endpointRobotX + c * b.endpointRobotY
                out.add(DeskewedBeam(b.bin, ox, oy, ex, ey, b.rangeM, truncated = false))
                if (out.size >= maxBeams) return out
            }
        }
        return out
    }

    /**
     * Relocalizes using fused multi-frame sweeps against [grid] (prefer passing
     * [PersistenceOccupancyGrid.toStructuralRelocGrid] to ignore transient clutter).
     */
    fun relocalize(
        sweeps: List<TimedDeskewedSweep>,
        grid: OccupancyGrid,
        visualPrior: VisualPlacePrior? = null,
        fullMapCenterPrior: Pose2D = Pose2D.IDENTITY,
        fullMapSearchRadiusM: Double = 6.0,
    ): RelocalizeResult {
        val startNs = System.nanoTime()
        val fusedBeams = fuseSweepsToLatestFrame(sweeps)
        if (fusedBeams.size < minFusedBeams) {
            return RelocalizeResult(
                accepted = false,
                reason = "TOO_FEW_FUSED_BEAMS",
                elapsedMs = elapsedMs(startNs),
            )
        }
        val pyramid = pyramidFor(grid)

        // Fast path: verify gimbal-compensated visual prior (XFeat / gradient descriptor)
        if (visualPrior != null && visualPrior.confidence >= 0.35) {
            val priorPose = visualPrior.toChassisPose()
            val localMatch = BranchAndBoundMatcher2D.match(
                beams = fusedBeams,
                pyramid = pyramid,
                prior = priorPose,
                linearWindowM = 1.0,
                angularWindowRad = Math.toRadians(35.0),
                angularStepRad = Math.toRadians(2.5),
                minScore = minAcceptScore,
            )
            if (localMatch.accepted) {
                val ambiguous = localMatch.secondBestScore > 0.0 &&
                    (localMatch.score - localMatch.secondBestScore) < minAmbiguityMargin
                if (!ambiguous) {
                    return RelocalizeResult(
                        accepted = true,
                        pose = localMatch.pose,
                        score = localMatch.score,
                        secondBestScore = localMatch.secondBestScore,
                        hitFraction = localMatch.score,
                        reason = "OK_VISUAL_BNB",
                        elapsedMs = elapsedMs(startNs),
                    )
                }
            }
        }

        // Global path: full-map Branch-and-Bound search over 360°
        val globalMatch = BranchAndBoundMatcher2D.match(
            beams = fusedBeams,
            pyramid = pyramid,
            prior = fullMapCenterPrior,
            linearWindowM = fullMapSearchRadiusM,
            angularWindowRad = Math.PI,
            angularStepRad = Math.toRadians(5.0),
            minScore = minAcceptScore,
            maxEvaluations = 120_000,
        )
        if (!globalMatch.accepted) {
            return RelocalizeResult(
                accepted = false,
                reason = "BNB_NO_MATCH",
                score = globalMatch.score,
                secondBestScore = globalMatch.secondBestScore,
                elapsedMs = elapsedMs(startNs),
            )
        }
        if (globalMatch.secondBestScore > 0.0 &&
            (globalMatch.score - globalMatch.secondBestScore) < minAmbiguityMargin
        ) {
            return RelocalizeResult(
                accepted = false,
                pose = globalMatch.pose,
                score = globalMatch.score,
                secondBestScore = globalMatch.secondBestScore,
                hitFraction = globalMatch.score,
                reason = "AMBIGUOUS_SYMMETRY_PEAK",
                elapsedMs = elapsedMs(startNs),
            )
        }

        // Fine local Branch-and-Bound polish (1.5° step inside ±0.25 m)
        val fineMatch = BranchAndBoundMatcher2D.match(
            beams = fusedBeams,
            pyramid = pyramid,
            prior = globalMatch.pose,
            linearWindowM = 0.25,
            angularWindowRad = Math.toRadians(8.0),
            angularStepRad = Math.toRadians(1.5),
            minScore = minAcceptScore,
            maxEvaluations = 25_000,
        )
        val bestPose = if (fineMatch.accepted && fineMatch.score >= globalMatch.score) fineMatch.pose else globalMatch.pose
        val bestScore = if (fineMatch.accepted && fineMatch.score >= globalMatch.score) fineMatch.score else globalMatch.score

        return RelocalizeResult(
            accepted = true,
            pose = bestPose,
            score = bestScore,
            secondBestScore = globalMatch.secondBestScore,
            hitFraction = bestScore,
            reason = "OK_GLOBAL_BNB",
            elapsedMs = elapsedMs(startNs),
        )
    }

    private fun pyramidFor(grid: OccupancyGrid): BranchAndBoundPyramid2D {
        val existing = cachedPyramid
        if (existing != null && cachedGrid === grid && cachedVersion == grid.mutationVersion) {
            return existing
        }
        val built = BranchAndBoundPyramid2D(grid, maxDepth = 3)
        cachedGrid = grid
        cachedVersion = grid.mutationVersion
        cachedPyramid = built
        return built
    }

    private fun elapsedMs(startNs: Long): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
}
