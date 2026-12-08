package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.facade.GridSnapshot
import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.core.navigation.planning.PlannedWaypoint
import dev.mibot.core.navigation.planning.WorldPoint
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * One committed frontier goal (WP-B2).
 *
 * The verdict locks the target once it is chosen: a later path is always
 * re-planned toward [goalWorld], never toward a different frontier. The goal is
 * released only by the five conditions in [TargetRelease].
 */
internal data class ActiveTarget(
    val goalCell: GridCell,
    val goalWorld: WorldPoint,
    val lockedAtMs: Long,
    /** Remaining path length measured when the goal was locked; the no-progress anchor. */
    val lockedRemainingPathM: Double,
    var waypoints: List<PlannedWaypoint>,
    var wpIndex: Int,
    var moveStepsTaken: Int = 0,
    /** Smallest remaining path length seen since lock; no progress = this barely moved. */
    var bestRemainingPathM: Double = lockedRemainingPathM,
    /** Consecutive real step failures; two in a row blacklist this goal. */
    var consecutiveRealFailures: Int = 0,
)

/** Outcome of the WP-A2 MOVE-end accepted-sweep wait. */
internal data class SweepAdvance(
    /** True when acceptedSweeps reached baseline + 1 within the poll budget. */
    val accepted: Boolean,
    val baseline: Long,
    val lastAcceptedSweeps: Long?,
    val lastScanFresh: Boolean?,
    val pollsUsed: Int,
)

/**
 * WP-A2 MOVE-end contract, isolated for unit tests: poll `/api/lidar/map/info`
 * up to [polls] times, 300 ms apart (≈1500 ms), until acceptedSweeps advances by
 * at least one from [baseline]. A timeout is reported, never thrown: the caller
 * records POST_MOVE_SWEEP_TIMEOUT and continues (scan freshness is separate).
 */
internal suspend fun awaitAcceptedSweepAdvance(
    baseline: Long,
    polls: Int = 5,
    pollMs: Long = 300L,
    read: suspend () -> LidarMapInfo?,
): SweepAdvance {
    var last: LidarMapInfo? = null
    var used = 0
    repeat(polls.coerceAtLeast(1)) { index ->
        used = index + 1
        last = read()
        val sweeps = last?.acceptedSweeps
        if (sweeps != null && sweeps >= baseline + 1) {
            return SweepAdvance(true, baseline, sweeps, last.scanFresh, used)
        }
        if (index < polls - 1) delay(pollMs)
    }
    return SweepAdvance(false, baseline, last?.acceptedSweeps, last?.scanFresh, used)
}

/** Why a committed target was released. Only [ARRIVED] and [SWEPT_CLEAR] are successes. */
internal enum class TargetRelease { ARRIVED, SWEPT_CLEAR, UNREACHABLE, NO_PROGRESS, FAILED_TWICE }

/**
 * Which releases permanently retire the target. A success is never blacklisted; the three
 * failure verdicts are.
 */
internal val TargetRelease.blacklistsTarget: Boolean
    get() = this == TargetRelease.UNREACHABLE || this == TargetRelease.NO_PROGRESS ||
        this == TargetRelease.FAILED_TWICE

/**
 * WP-B2 step-end order, isolated for unit tests.
 *
 * The segment-end verdicts decide first; the "two consecutive real failures" rule is only the
 * fallback. A step that ends a segment with the second real failure must still be released as
 * [TargetRelease.ARRIVED] or [TargetRelease.SWEPT_CLEAR] (and not blacklisted) when the pose or
 * the lidar already proved the goal: failure means the step did not complete, not that the
 * commitment is wrong.
 */
internal fun stepEndRelease(segmentEnd: TargetRelease?, failuresAtMax: Boolean): TargetRelease? =
    segmentEnd ?: if (failuresAtMax) TargetRelease.FAILED_TWICE else null

/**
 * Pure geometry / judgement helpers for the committed-target loop. No Android,
 * no transport: every rule here is unit-testable on a synthetic grid.
 */
internal object ExplorePathMath {
    /** Intermediate (pruned corner) waypoints are "reached" at 250 mm. */
    const val INTERMEDIATE_ARRIVAL_M = 0.25
    /** The final frontier cell is "reached" at 300 mm. */
    const val FINAL_ARRIVAL_M = 0.30
    const val NO_PROGRESS_MIN_SHRINK_M = 0.15
    const val NO_PROGRESS_MAX_MOVE_STEPS = 2
    const val NO_PROGRESS_LOCK_MS = 20_000L
    /** Verdict: a goal released as swept-clear when fewer than 4 frontier cells remain within 5 cells (500 mm at 0.1 m). */
    const val SWEPT_CLEAR_RADIUS_CELLS = 5
    const val SWEPT_CLEAR_MIN_FRONTIER_CELLS = 4

    /**
     * Index of the next pruned waypoint the chassis has not reached: the first
     * farther than 250 mm, except the last one (the goal) which uses 300 mm.
     * Null means the whole route is behind the chassis.
     */
    fun nextWaypointIndex(
        waypoints: List<PlannedWaypoint>,
        pose: Pose2D,
    ): Int? = nextWaypointIndexFrom(waypoints, 0, pose)

    /**
     * Same rule, but only scans forward from [fromIndex].
     *
     * A step-by-step executor must not regress to an earlier waypoint it already
     * passed just because that anchor is now behind the chassis. The exploration
     * round re-scans from 0 on every decision; the goto chain keeps its own
     * monotonic cursor through this function.
     */
    fun nextWaypointIndexFrom(
        waypoints: List<PlannedWaypoint>,
        fromIndex: Int,
        pose: Pose2D,
    ): Int? {
        if (!pose.isFinite) return null
        if (waypoints.isEmpty()) return null
        val start = fromIndex.coerceIn(0, waypoints.lastIndex)
        for (index in start until waypoints.size) {
            val radius = if (index == waypoints.lastIndex) FINAL_ARRIVAL_M else INTERMEDIATE_ARRIVAL_M
            val point = waypoints[index]
            if (PoseMath.distance(pose, Pose2D(point.xM, point.yM, 0.0)) > radius) return index
        }
        return null
    }

    /** Path length from [pose] through [waypoints] starting at [fromIndex]. */
    fun remainingPathM(
        waypoints: List<PlannedWaypoint>,
        fromIndex: Int,
        pose: Pose2D,
    ): Double {
        if (fromIndex !in waypoints.indices || !pose.isFinite) return Double.POSITIVE_INFINITY
        var total = 0.0
        var previousX = pose.xM
        var previousY = pose.yM
        for (index in fromIndex until waypoints.size) {
            val point = waypoints[index]
            total += hypot(point.xM - previousX, point.yM - previousY)
            previousX = point.xM
            previousY = point.yM
        }
        return total
    }

    /**
     * Frontier cells (raw FREE with an UNKNOWN 4-neighbour, map edges counted)
     * inside [radiusCells] of [center]. This is the "has the lidar already swept
     * this goal clear?" evidence, measured on the same grid the planner sees.
     */
    fun frontierCellsNear(
        grid: GridSnapshot,
        center: GridCell,
        radiusCells: Int = SWEPT_CLEAR_RADIUS_CELLS,
    ): Int {
        if (radiusCells < 0) return 0
        var count = 0
        for (dy in -radiusCells..radiusCells) {
            for (dx in -radiusCells..radiusCells) {
                if (dx * dx + dy * dy > radiusCells * radiusCells) continue
                val x = center.x + dx
                val y = center.y + dy
                if (!grid.inBounds(x, y)) continue
                if (grid.stateAt(x, y) != GridCellState.FREE) continue
                if (hasUnknownNeighbour(grid, x, y)) count++
            }
        }
        return count
    }

    fun sweptClear(grid: GridSnapshot, goalCell: GridCell): Boolean =
        frontierCellsNear(grid, goalCell) < SWEPT_CLEAR_MIN_FRONTIER_CELLS

    /**
     * No-progress release: after at least 2 MOVE steps (or 20 s committed), the
     * best remaining path has to have shrunk by 150 mm. Otherwise the goal is
     * blacklisted instead of being re-driven forever.
     */
    fun noProgress(target: ActiveTarget, nowMs: Long): Boolean {
        val longEnough = target.moveStepsTaken >= NO_PROGRESS_MAX_MOVE_STEPS ||
            nowMs - target.lockedAtMs >= NO_PROGRESS_LOCK_MS
        if (!longEnough) return false
        val shrink = target.lockedRemainingPathM - target.bestRemainingPathM
        return !shrink.isFinite() || shrink < NO_PROGRESS_MIN_SHRINK_M
    }

    /** Rounded cell distance helper used by the 500 mm sweep-clear radius. */
    fun radiusCellsFor(grid: GridSnapshot, metres: Double): Int {
        if (grid.resolutionM <= 0.0) return SWEPT_CLEAR_RADIUS_CELLS
        return (metres / grid.resolutionM).roundToInt().coerceAtLeast(1)
    }

    private fun hasUnknownNeighbour(grid: GridSnapshot, x: Int, y: Int): Boolean =
        grid.stateAt(x - 1, y) == GridCellState.UNKNOWN ||
            grid.stateAt(x + 1, y) == GridCellState.UNKNOWN ||
            grid.stateAt(x, y - 1) == GridCellState.UNKNOWN ||
            grid.stateAt(x, y + 1) == GridCellState.UNKNOWN
}
