package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.LIDAR_MAX_RANGE_M
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Thresholds for turning one 90-bin lidar sweep into a "blocked sector"
 * judgement. All ranges are metres, all angles radians in the robot frame
 * (0 = chassis +X, counter-clockwise positive).
 */
data class BlockageLimits(
    /** Any echo closer than this inside the heading window counts as a dynamic block. */
    val stopRangeM: Double = 0.35,
    /** Only bins within this angular distance of the desired heading are considered. */
    val halfWindowRad: Double = Math.toRadians(30.0),
    /** A contiguous run must cover this many bins to count... */
    val minRunBins: Int = 2,
    /** ...unless its closest echo is below `stopRangeM * emergencySingleBinRatio`. */
    val emergencySingleBinRatio: Double = 0.5,
    /** Sweeps older than this are stale and cannot justify a replan. */
    val maxSweepAgeMs: Long = 500,
)

enum class BlockageStatus { OK, NO_SWEEP, STALE_SWEEP, NO_RANGES, LIDAR_DISABLED }

/** One contiguous group of bins (circular over the 90-bin ring) that is inside the stop range. */
data class BlockedRun(
    val firstBin: Int,
    val lastBin: Int,
    val binCount: Int,
    val minRangeM: Double,
    val centerBearingRobotRad: Double,
)

/**
 * Result of one blockage evaluation. [nearestRangeM] is
 * [Double.POSITIVE_INFINITY] when no considered bin returned an echo; it is
 * never 0.0 for "no echo".
 */
data class BlockageReport(
    val status: BlockageStatus,
    val blockedRuns: List<BlockedRun> = emptyList(),
    val nearestRangeM: Double = Double.POSITIVE_INFINITY,
    val nearestBearingRobotRad: Double = Double.NaN,
    val consideredBins: Int = 0,
    val sweepAtMs: Long = 0L,
) {
    val detected: Boolean get() = status == BlockageStatus.OK && blockedRuns.isNotEmpty()
}

/**
 * Pure detector: sweep + desired heading in, blocked sector out. It holds no
 * timer and remembers nothing between calls.
 */
class LidarBlockageDetector(private val limits: BlockageLimits = BlockageLimits()) {

    fun detect(sweep: LidarSweep?, headingRobotRad: Double, nowMs: Long = 0L): BlockageReport {
        if (sweep == null) {
            return BlockageReport(BlockageStatus.NO_SWEEP)
        }
        if (!sweep.enabled) {
            return BlockageReport(BlockageStatus.LIDAR_DISABLED, sweepAtMs = sweep.sweepAtMs)
        }
        if (!sweep.fresh) {
            return BlockageReport(BlockageStatus.STALE_SWEEP, sweepAtMs = sweep.sweepAtMs)
        }
        val ranges = sweep.rangesM
        if (ranges == null || ranges.size != LIDAR_BIN_COUNT_FOR_PLANNING) {
            return BlockageReport(BlockageStatus.NO_RANGES, sweepAtMs = sweep.sweepAtMs)
        }
        val ageMs = effectiveAgeMs(sweep, nowMs)
        if (ageMs > limits.maxSweepAgeMs) {
            return BlockageReport(BlockageStatus.STALE_SWEEP, sweepAtMs = sweep.sweepAtMs)
        }
        if (!headingRobotRad.isFinite()) {
            return BlockageReport(BlockageStatus.NO_SWEEP, sweepAtMs = sweep.sweepAtMs)
        }

        val masked = BooleanArray(ranges.size)
        var considered = 0
        var nearestRange = Double.POSITIVE_INFINITY
        var nearestBearing = Double.NaN
        for (bin in ranges.indices) {
            val bearing = sweep.bearingRad(bin)
            val delta = abs(PoseMath.angleDelta(headingRobotRad, bearing))
            if (delta > limits.halfWindowRad) continue
            considered++
            val range = ranges[bin]
            if (!range.isFinite() || range <= 0.0) continue
            if (range < nearestRange) {
                nearestRange = range
                nearestBearing = bearing
            }
            if (range > limits.stopRangeM) continue
            masked[bin] = true
        }

        val runs = buildRuns(masked, ranges, sweep::bearingRad, limits)
        return BlockageReport(
            status = BlockageStatus.OK,
            blockedRuns = runs,
            nearestRangeM = nearestRange,
            nearestBearingRobotRad = nearestBearing,
            consideredBins = considered,
            sweepAtMs = sweep.sweepAtMs,
        )
    }

    private fun effectiveAgeMs(sweep: LidarSweep, nowMs: Long): Long {
        var age = sweep.ageMs
        if (nowMs > 0 && sweep.receivedAtMs > 0 && nowMs >= sweep.receivedAtMs) {
            val wallAge = nowMs - sweep.receivedAtMs
            if (wallAge > age) age = wallAge
        }
        return age
    }

    /**
     * Contiguous-run extraction over the circular bin ring, started just after
     * an unblocked bin so a run that crosses bin 89 -> 0 is captured in one
     * piece and no bin can end up in two runs.
     */
    private fun buildRuns(
        masked: BooleanArray,
        ranges: DoubleArray,
        bearingRad: (Int) -> Double,
        limits: BlockageLimits,
    ): List<BlockedRun> {
        val count = masked.size
        if (count == 0) return emptyList()
        val firstUnmasked = masked.indexOfFirst { !it }
        if (firstUnmasked == -1) {
            // The whole ring is inside the stop range; report it as one run.
            return listOf(makeRun(0, count - 1, count, ranges, bearingRad, limits))
        }
        val runs = ArrayList<BlockedRun>()
        var cursor = 0
        while (cursor < count) {
            val index = (firstUnmasked + cursor) % count
            if (!masked[index]) {
                cursor++
                continue
            }
            var length = 0
            var last = index
            while (cursor + length < count && masked[(firstUnmasked + cursor + length) % count]) {
                last = (firstUnmasked + cursor + length) % count
                length++
            }
            runs.add(makeRun(index, last, length, ranges, bearingRad, limits))
            cursor += length
        }
        return runs.filter { run ->
            run.binCount >= limits.minRunBins ||
                run.minRangeM < limits.stopRangeM * limits.emergencySingleBinRatio
        }
    }

    private fun makeRun(
        firstBin: Int,
        lastBin: Int,
        binCount: Int,
        ranges: DoubleArray,
        bearingRad: (Int) -> Double,
        limits: BlockageLimits,
    ): BlockedRun {
        var minRange = Double.POSITIVE_INFINITY
        var cosSum = 0.0
        var sinSum = 0.0
        var counted = 0
        for (offset in 0 until binCount) {
            val bin = (firstBin + offset) % ranges.size
            val range = ranges[bin]
            if (!range.isFinite() || range <= 0.0 || range > limits.stopRangeM) continue
            if (range < minRange) minRange = range
            val bearing = bearingRad(bin)
            cosSum += cos(bearing)
            sinSum += sin(bearing)
            counted++
        }
        val center = if (counted == 0) 0.0 else PoseMath.normalizeAngle(atan2(sinSum, cosSum))
        return BlockedRun(firstBin, lastBin, binCount, minRange, center)
    }
}

/**
 * Dynamic obstacle overlay: the cells the lidar actually saw inside the
 * blocked sector, expressed as grid cells. These are injected into one plan
 * call only; the persistent occupancy grid is never modified.
 */
object DynamicObstacleOverlay {

    /**
     * Maps each given bin's echo to the single grid cell that contains the
     * measured surface.
     *
     * Only the *hit* cell becomes an obstacle. The cells a ray crossed on its
     * way there are empty floor: the mapper clears them, and so must this
     * overlay. Marking the crossed cells made a 1.5 m long corridor of lethal
     * cells out of one echo, and with inflation that sealed the robot into its
     * own cell so a local replan could never find a way out.
     *
     * Bins without an echo (or with an echo beyond `maxRangeM`) are skipped;
     * the robot's own cell is never included, and an echo that lands inside the
     * robot's own cell cannot be an obstacle in front of it.
     */
    fun fromSweep(
        grid: OccupancyGrid,
        pose: Pose2D,
        sweep: LidarSweep,
        bins: Collection<Int>,
        maxRangeM: Double = LIDAR_MAX_RANGE_M,
        maxCells: Int = 4_000,
    ): Set<GridCell> {
        val out = LinkedHashSet<GridCell>()
        if (!pose.isFinite) return out
        val start = grid.worldToCell(pose.xM, pose.yM) ?: return out
        for (bin in bins) {
            // An echo beyond the overlay horizon is real but too far to plan
            // around; never fabricate an obstacle at the truncation distance.
            val range = sweep.rangeM(bin)
            if (!range.isFinite() || range <= 0.0 || range > maxRangeM) continue
            val bearing = pose.yawRad + sweep.bearingRad(bin)
            val cell = grid.worldToCellUnbounded(
                pose.xM + cos(bearing) * range,
                pose.yM + sin(bearing) * range,
            ) ?: continue
            if (grid.inBounds(cell.x, cell.y) && cell != start) out.add(cell)
            if (out.size >= maxCells) break
        }
        return out
    }
}

/** One local replan attempt: current pose, the original goal, and the live sweep. */
data class LocalReplanRequest(
    val grid: OccupancyGrid,
    val robotPose: Pose2D,
    val goal: WorldPoint,
    val sweep: LidarSweep?,
    val headingRobotRad: Double,
    val nowMs: Long,
    val planOptions: PlanOptions = PlanOptions(),
    val blockageLimits: BlockageLimits = BlockageLimits(),
    val overlayMaxRangeM: Double = 1.5,
)

/**
 * Pluggable local replanner. Implementations must be pure: no timers, no
 * device calls, and no mutation of the persistent grid.
 */
interface LocalReplanStrategy {
    val strategyId: String
    fun replan(request: LocalReplanRequest): LocalReplanOutcome
}

sealed interface LocalReplanOutcome {
    val strategyId: String

    data class Replanned(
        val path: List<PlannedWaypoint>,
        val injectedCells: Int,
        val blockage: BlockageReport,
        override val strategyId: String,
    ) : LocalReplanOutcome

    data class Failed(
        val code: PlanErrorCode,
        val detail: String,
        val blockage: BlockageReport,
        override val strategyId: String,
    ) : LocalReplanOutcome
}

/**
 * Naive strategy: detect the blocked sector, inject its cells as dynamic
 * obstacles, and run the global planner around them. Replaceable through
 * [LocalReplanStrategy] without touching the state machine.
 */
class AStarLocalReplanner(
    private val planner: GlobalPathPlanner = GlobalPathPlanner(),
) : LocalReplanStrategy {

    override val strategyId: String = "astar-overlay-v1"

    override fun replan(request: LocalReplanRequest): LocalReplanOutcome {
        val detector = LidarBlockageDetector(request.blockageLimits)
        val report = detector.detect(request.sweep, request.headingRobotRad, request.nowMs)
        // A non-OK report (no sweep / stale / lidar off / no ranges) is not a
        // "clear road": it is "no measurement". Planning the untouched grid in
        // that state would silently turn missing evidence into a route, so the
        // attempt fails and the recovery machine holds/retries/STOPs instead.
        if (report.status != BlockageStatus.OK) {
            return LocalReplanOutcome.Failed(
                code = PlanErrorCode.UNREACHABLE,
                detail = "雷达状态 ${report.status}：没有可信扫描，拒绝把未知当成通路",
                blockage = report,
                strategyId = strategyId,
            )
        }
        val overlay: Set<GridCell> = if (report.detected) {
            val bins = report.blockedRuns.flatMap { run ->
                (0 until run.binCount).map { offset -> (run.firstBin + offset) % LIDAR_BIN_COUNT_FOR_PLANNING }
            }
            DynamicObstacleOverlay.fromSweep(
                grid = request.grid,
                pose = request.robotPose,
                sweep = request.sweep!!,
                bins = bins,
                maxRangeM = request.overlayMaxRangeM,
            )
        } else {
            emptySet()
        }
        return when (val result = planner.plan(
            grid = request.grid,
            start = request.robotPose,
            goal = request.goal,
            options = request.planOptions,
            dynamicObstacles = overlay,
        )) {
            is PlanResult.Success -> LocalReplanOutcome.Replanned(
                path = result.waypoints,
                injectedCells = overlay.size,
                blockage = report,
                strategyId = strategyId,
            )
            is PlanResult.Failure -> LocalReplanOutcome.Failed(
                code = result.code,
                detail = result.detail,
                blockage = report,
                strategyId = strategyId,
            )
        }
    }
}

internal const val LIDAR_BIN_COUNT_FOR_PLANNING = 90
