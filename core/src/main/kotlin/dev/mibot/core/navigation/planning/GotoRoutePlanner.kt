package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.facade.GridSnapshot
import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import kotlin.math.abs
import kotlin.math.ceil

/** The concrete operator-facing reason a fixed-goal route was refused. */
enum class GotoRejectReason {
    /** The requested coordinates were not finite. */
    INVALID_GOAL,

    /** The goal falls outside the current grid. */
    OUT_OF_BOUNDS,

    /** The chassis' own cell is occupied or its clearance disk is blocked. */
    START_BLOCKED,

    /** The chassis' own cell has never been observed and the caller did not opt in. */
    START_UNKNOWN,

    /** The goal cell is occupied or inside an obstacle's clearance ring. */
    GOAL_BLOCKED,

    /** The goal is in a never-observed cell; UNKNOWN is not a driving target. */
    GOAL_UNKNOWN,

    /** A* found no traversable path between the two cells. */
    NO_PATH,
}

/** Result of one App-side fixed-goal plan. A rejection never carries a partial route. */
sealed interface GotoRoute {
    data class Ready(
        val waypoints: List<PlannedWaypoint>,
        val pathLengthM: Double,
        /**
         * Non-null when [GotoRoutePlanner.Options.snapUnreachableGoal] was enabled and the
         * requested goal was out-of-bounds, inside an obstacle/inflation ring, unknown, or
         * unreachable, so the planner projected it onto the nearest reachable free cell.
         */
        val snappedGoal: WorldPoint? = null,
    ) : GotoRoute

    data class Rejected(
        val reason: GotoRejectReason,
        val detail: String,
    ) : GotoRoute
}

/**
 * App-side route planning for one fixed goal ("go to the selected point" / "go home").
 *
 * It deliberately reuses the same `GlobalPathPlanner` (A*, HARD inflation) and the
 * same LOS string-pulling that the exploration coordinator uses through
 * `NavigationController`, so the goto chain cannot develop a second planning
 * dialect. The only extra rules here are the goal policies:
 *
 * - a selected map point is a *normal* target: an OCCUPIED or UNKNOWN goal is
 *   refused, because neither is evidence of drivable floor;
 * - a remembered home pose is the cell the chassis actually stood on, which the
 *   mapper never observes. It gets the same standing-position exemptions as
 *   `ReturnHomePlanner` (`allowUnknownGoal` / `goalExemptFromInflation`), and
 *   lethal cells are still never exempted.
 *
 * A successful route is still only a route: it does not grant STOP/ARM/watchdog
 * permissions. The coordinator sends finite ESP goals and the firmware remains
 * the physical authority.
 */
object GotoRoutePlanner {
    /** Locked goto inflation radius: the same 0.20 m the exploration round uses. */
    const val ROBOT_RADIUS_M = 0.20
    /**
     * Flexible narrow-passage hard core for the 20 x 15 cm chassis (7.5 cm half-width + 2.5 cm margin).
     * Paired with [NARROW_SOFT_RADIUS_M] so the planner prefers open corridors when available
     * yet still threads narrow indoor gaps (e.g. 24-35 cm between desk legs) instead of refusing.
     */
    const val NARROW_HARD_RADIUS_M = 0.10
    const val NARROW_SOFT_RADIUS_M = 0.22

    data class Options(
        val robotRadiusM: Double = ROBOT_RADIUS_M,
        /**
         * True only for a pose recorded as "home": the chassis stood there, so its
         * own cell may legitimately still be UNKNOWN / inside the clearance ring.
         */
        val rememberedStandingPose: Boolean = false,
        /**
         * When true, an unreachable / out-of-bounds / inflated / unknown target is
         * automatically snapped to the nearest BFS-reachable inflation-safe free cell
         * instead of rejecting the goto request.
         */
        val snapUnreachableGoal: Boolean = false,
        /**
         * Enables tiered narrow-passage inflation (hard core 0.10 m, soft preference 0.22 m)
         * tailored to the 20 x 15 cm chassis with elastic bumper recovery.
         */
        val flexibleNarrowPassage: Boolean = false,
    )

    /** Plans against a live facade [GridSnapshot] (the exploration data plane). */
    fun plan(
        snapshot: GridSnapshot,
        pose: Pose2D,
        goal: WorldPoint,
        options: Options = Options(),
    ): GotoRoute = plan(occupancyOf(snapshot), pose, goal, options)

    /**
     * Plans against an `OccupancyGrid`. Failure codes are mapped to operator-facing
     * [GotoRejectReason]s; the planner's own detail is preserved without inventing
     * a "closest free cell".
     */
    fun plan(
        grid: OccupancyGrid,
        pose: Pose2D,
        goal: WorldPoint,
        options: Options = Options(),
    ): GotoRoute {
        if (!pose.isFinite || !goal.isFinite) {
            return GotoRoute.Rejected(GotoRejectReason.INVALID_GOAL, "目标坐标不是有限数")
        }
        if (!options.robotRadiusM.isFinite() || options.robotRadiusM < 0.0) {
            return GotoRoute.Rejected(GotoRejectReason.INVALID_GOAL, "机器人半径非法")
        }
        val effectiveHardRadiusM = if (options.flexibleNarrowPassage) {
            minOf(options.robotRadiusM, NARROW_HARD_RADIUS_M)
        } else {
            options.robotRadiusM
        }
        val effectiveSoftRadiusM = if (options.flexibleNarrowPassage) {
            maxOf(NARROW_SOFT_RADIUS_M, effectiveHardRadiusM + 0.12)
        } else {
            options.robotRadiusM + 0.14
        }
        val effectiveSoftWeight = if (options.flexibleNarrowPassage) 3.2 else 2.5
        val hardFloorCells = ceil(effectiveHardRadiusM / grid.resolutionM).toInt().coerceAtLeast(1)
        val planOptions = PlanOptions(
            robotRadiusM = effectiveHardRadiusM,
            inflationMode = InflationMode.SOFT,
            softInflationRadiusM = effectiveSoftRadiusM,
            softCostWeight = effectiveSoftWeight,
            softHardFloorCells = hardFloorCells,
            unknownTraversable = false,
            // The start is the chassis' current standing cell, which the mapper
            // never writes. The goal is exempt only when it is a recorded standing
            // pose (home), never for an arbitrary selected point.
            allowUnknownStart = true,
            startExemptFromInflation = true,
            allowUnknownGoal = options.rememberedStandingPose,
            goalExemptFromInflation = options.rememberedStandingPose,
            smoothPath = true,
            costAwareSmoothing = true,
        )
        val planner = GlobalPathPlanner()
        val result = planner.plan(grid, pose, goal, planOptions)
        if (result is PlanResult.Success) {
            return GotoRoute.Ready(result.waypoints, result.pathLengthM, snappedGoal = null)
        }
        val failure = result as PlanResult.Failure
        if (options.snapUnreachableGoal && isSnappableFailure(failure.code)) {
            val snapped = findNearestReachableGoal(grid, pose, goal, options)
            if (snapped != null) {
                val dx = snapped.xM - pose.xM
                val dy = snapped.yM - pose.yM
                if (dx * dx + dy * dy <= 1e-6) {
                    return GotoRoute.Ready(emptyList(), 0.0, snappedGoal = snapped)
                }
                val replan = planner.plan(grid, pose, snapped, planOptions)
                if (replan is PlanResult.Success) {
                    return GotoRoute.Ready(replan.waypoints, replan.pathLengthM, snappedGoal = snapped)
                }
            }
        }
        return GotoRoute.Rejected(
            reason = reasonOf(failure.code),
            detail = detailOf(failure.code, failure.detail),
        )
    }

    private fun isSnappableFailure(code: PlanErrorCode): Boolean = when (code) {
        PlanErrorCode.OUT_OF_BOUNDS,
        PlanErrorCode.GOAL_IN_OBSTACLE,
        PlanErrorCode.GOAL_UNKNOWN,
        PlanErrorCode.UNREACHABLE,
        PlanErrorCode.NO_PATH_WITHIN_LIMITS -> true
        else -> false
    }

    /**
     * BFS flood-fill from the robot's current cell across all HARD-inflated traversable
     * free cells, returning the world center of the reachable cell closest to [goal].
     */
    private fun findNearestReachableGoal(
        grid: OccupancyGrid,
        pose: Pose2D,
        goal: WorldPoint,
        options: Options,
    ): WorldPoint? {
        val startCell = grid.worldToCell(pose.xM, pose.yM) ?: return null
        val effectiveHardRadiusM = if (options.flexibleNarrowPassage) {
            minOf(options.robotRadiusM, NARROW_HARD_RADIUS_M)
        } else {
            options.robotRadiusM
        }
        val exemptRadiusCells = ceil(effectiveHardRadiusM / grid.resolutionM).toInt()
        val costmap = PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = effectiveHardRadiusM,
            overlay = emptyList(),
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
            selfExemptCenters = listOf(startCell),
            selfExemptRadiusCells = exemptRadiusCells,
        )
        val w = costmap.width
        val h = costmap.height
        val startIdx = startCell.y * w + startCell.x
        if (costmap.lethal[startIdx]) return null

        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h)
        val steps = IntArray(w * h)
        var head = 0
        var tail = 0
        visited[startIdx] = true
        queue[tail++] = startIdx

        var bestX = startCell.x
        var bestY = startCell.y
        var bestSteps = 0
        var bestDistSq = run {
            val dx = pose.xM - goal.xM
            val dy = pose.yM - goal.yM
            dx * dx + dy * dy
        }
        var foundFreeNeighbor = false

        val dirs = intArrayOf(
            1, 0, -1, 0, 0, 1, 0, -1,
            1, 1, 1, -1, -1, 1, -1, -1,
        )

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % w
            val cy = cur / w
            val curStep = steps[cur]

            if (cur != startIdx) {
                val wx = grid.originXM + (cx + 0.5) * grid.resolutionM
                val wy = grid.originYM + (cy + 0.5) * grid.resolutionM
                val dx = wx - goal.xM
                val dy = wy - goal.yM
                val distSq = dx * dx + dy * dy
                if (distSq < bestDistSq - 1e-9 || (abs(distSq - bestDistSq) <= 1e-9 && curStep < bestSteps)) {
                    bestDistSq = distSq
                    bestSteps = curStep
                    bestX = cx
                    bestY = cy
                    foundFreeNeighbor = true
                }
            }

            var d = 0
            while (d < dirs.size) {
                val dx = dirs[d]
                val dy = dirs[d + 1]
                d += 2
                val nx = cx + dx
                val ny = cy + dy
                if (nx !in 0 until w || ny !in 0 until h) continue
                val nIdx = ny * w + nx
                if (visited[nIdx]) continue
                if (!costmap.isFreeCell(unknownTraversable = false, nIdx)) continue
                if (dx != 0 && dy != 0) {
                    val adj1 = cy * w + nx
                    val adj2 = ny * w + cx
                    val ok1 = adj1 == startIdx || costmap.isFreeCell(unknownTraversable = false, adj1)
                    val ok2 = adj2 == startIdx || costmap.isFreeCell(unknownTraversable = false, adj2)
                    if (!ok1 || !ok2) continue
                }
                visited[nIdx] = true
                steps[nIdx] = curStep + 1
                queue[tail++] = nIdx
            }
        }

        if (!foundFreeNeighbor) {
            return WorldPoint(pose.xM, pose.yM)
        }
        return WorldPoint(
            xM = grid.originXM + (bestX + 0.5) * grid.resolutionM,
            yM = grid.originYM + (bestY + 0.5) * grid.resolutionM,
        )
    }

    /**
     * LOS recheck for the current segment, using the same HARD inflation and the
     * same standing-cell exemptions as the route it is checking. A "clear" answer
     * is only a reason to keep the planned route; it never creates one.
     */
    fun isSegmentClear(
        snapshot: GridSnapshot,
        from: Pose2D,
        to: WorldPoint,
        options: Options = Options(),
    ): Boolean = isSegmentClear(occupancyOf(snapshot), from, to, options)

    fun isSegmentClear(
        grid: OccupancyGrid,
        from: Pose2D,
        to: WorldPoint,
        options: Options = Options(),
    ): Boolean {
        if (!from.isFinite || !to.isFinite || !options.robotRadiusM.isFinite() ||
            options.robotRadiusM < 0.0
        ) {
            return false
        }
        val startCell = grid.worldToCell(from.xM, from.yM) ?: return false
        val goalCell = grid.worldToCell(to.xM, to.yM) ?: return false
        val effectiveHardRadiusM = if (options.flexibleNarrowPassage) {
            minOf(options.robotRadiusM, NARROW_HARD_RADIUS_M)
        } else {
            options.robotRadiusM
        }
        val exemptRadiusCells = ceil(effectiveHardRadiusM / grid.resolutionM).toInt()
        val exempt = ArrayList<GridCell>(2)
        exempt += startCell
        if (options.rememberedStandingPose) exempt += goalCell
        val costmap = PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = effectiveHardRadiusM,
            overlay = emptyList(),
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
            selfExemptCenters = exempt,
            selfExemptRadiusCells = exemptRadiusCells,
        )
        val startIndex = startCell.y * costmap.width + startCell.x
        var x = startCell.x
        var y = startCell.y
        val targetX = goalCell.x
        val targetY = goalCell.y
        val dx = abs(targetX - x)
        val dy = -abs(targetY - y)
        val sx = if (x < targetX) 1 else -1
        val sy = if (y < targetY) 1 else -1
        var error = dx + dy
        while (true) {
            val index = y * costmap.width + x
            val exemptStandingGoal = options.rememberedStandingPose &&
                x == targetX && y == targetY && !costmap.lethal[index]
            if (index != startIndex && !exemptStandingGoal &&
                !costmap.isFreeCell(unknownTraversable = false, index)
            ) {
                return false
            }
            if (x == targetX && y == targetY) return true
            val twice = 2 * error
            if (twice >= dy) {
                error += dy
                x += sx
            }
            if (twice <= dx) {
                error += dx
                y += sy
            }
        }
    }

    /** Rebuilds the planner's occupancy view from the facade's immutable snapshot. */
    fun occupancyOf(snapshot: GridSnapshot): OccupancyGrid = OccupancyGrid.fromInt8(
        payload = snapshot.copyCells(),
        width = snapshot.width,
        height = snapshot.height,
        resolutionM = snapshot.resolutionM,
        originXM = snapshot.originXM,
        originYM = snapshot.originYM,
    )

    private fun reasonOf(code: PlanErrorCode): GotoRejectReason = when (code) {
        PlanErrorCode.INVALID_REQUEST -> GotoRejectReason.INVALID_GOAL
        PlanErrorCode.OUT_OF_BOUNDS -> GotoRejectReason.OUT_OF_BOUNDS
        PlanErrorCode.START_IN_OBSTACLE -> GotoRejectReason.START_BLOCKED
        PlanErrorCode.START_UNKNOWN -> GotoRejectReason.START_UNKNOWN
        PlanErrorCode.GOAL_IN_OBSTACLE -> GotoRejectReason.GOAL_BLOCKED
        PlanErrorCode.GOAL_UNKNOWN -> GotoRejectReason.GOAL_UNKNOWN
        PlanErrorCode.UNREACHABLE, PlanErrorCode.NO_PATH_WITHIN_LIMITS ->
            GotoRejectReason.NO_PATH
        // A goto route has no home planner of its own; NO_HOME can never be produced here.
        PlanErrorCode.NO_HOME -> GotoRejectReason.INVALID_GOAL
    }

    private fun detailOf(code: PlanErrorCode, plannerDetail: String): String = when (code) {
        PlanErrorCode.INVALID_REQUEST -> "目标坐标无效"
        PlanErrorCode.OUT_OF_BOUNDS -> "目标在栅格范围外"
        PlanErrorCode.START_IN_OBSTACLE -> "起点格为占据或在障碍膨胀半径内，请先驶离"
        PlanErrorCode.START_UNKNOWN -> "起点格未观测，拒绝在没有位姿证据时规划"
        PlanErrorCode.GOAL_IN_OBSTACLE -> "目标在障碍或膨胀半径内，不能作为执行目标"
        PlanErrorCode.GOAL_UNKNOWN -> "目标位于未知区域，不能作为执行目标"
        PlanErrorCode.UNREACHABLE,
        PlanErrorCode.NO_PATH_WITHIN_LIMITS -> "起点到目标之间没有可通行路径"
        PlanErrorCode.NO_HOME -> plannerDetail.ifBlank { "尚未记录家位姿" }
    }
}
