package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A point in the same right-handed metric frame as `Pose2D` (metres). */
data class WorldPoint(val xM: Double, val yM: Double) {
    val isFinite: Boolean get() = xM.isFinite() && yM.isFinite()
}

/** One executable path point: cell centre in world coordinates plus the cell it came from. */
data class PlannedWaypoint(val xM: Double, val yM: Double, val cellX: Int, val cellY: Int)

/** How inflated cells are treated: HARD blocks them, SOFT only raises traversal cost. */
enum class InflationMode { HARD, SOFT }

/**
 * Bounds that keep one plan bounded in time and memory.
 * [maxExpandedCells] is a hard cap on A* pops; exceeding it is a failure code,
 * never a partially returned path.
 */
data class PlanLimits(
    val maxExpandedCells: Int = 200_000,
    val maxPathCells: Int = 20_000,
)

data class PlanOptions(
    /**
     * Robot footprint radius used for inflation. The default is a placeholder
     * until the chassis footprint is measured; callers may override.
     */
    val robotRadiusM: Double = DEFAULT_ROBOT_RADIUS_M,
    val inflationMode: InflationMode = InflationMode.HARD,
    /** SOFT mode's penalty ring radius; 0 means "same as robotRadiusM". */
    val softInflationRadiusM: Double = 0.0,
    val softCostWeight: Double = 2.0,
    /**
     * SOFT mode's hard standoff floor in cells (same inscribed-disk convention
     * as HARD inflation): cells in this ring are never enterable, and the
     * penalty ring beyond it only decides how much cheaper "further away" is.
     * Without a floor, SOFT mode has no hard-banned cell at all, so a
     * favourable cost trade could hug or clip the obstacle.
     *
     * 1 by default (the four orthogonally touching cells are hard-banned).
     * 0 is an explicit opt-out for a caller that knows a gap is narrower than
     * this floor; it restores cost-only behaviour and is not the default.
     */
    val softHardFloorCells: Int = PlanCostmapBuilder.DEFAULT_SOFT_HARD_FLOOR_CELLS,
    /** Traverse never-observed cells. Off by default: unknown is not free. */
    val unknownTraversable: Boolean = false,
    /**
     * The robot's own cell is never written by the mapper, so it may legitimately
     * be UNKNOWN at plan time; this exemption applies to the start cell only.
     *
     * Off by default: UNKNOWN is not traversable unless the caller explicitly
     * says the start cell is the chassis's standing cell. A facade that knows the
     * pose is the robot's own position may opt in; a bare planner call may not
     * inherit that assumption for free.
     */
    val allowUnknownStart: Boolean = false,
    /**
     * Whether the start cell itself may sit inside the inflation ring (the robot
     * is already there). The rest of the path still needs full clearance.
     *
     * The same exemption covers the inflation disk that would otherwise cover
     * the chassis' own footprint around the start cell: a close obstacle must
     * not inflate back over every neighbouring cell. Lethal cells are never
     * exempt, so this cannot open a route through a wall.
     */
    val startExemptFromInflation: Boolean = true,
    /**
     * The goal is a previously occupied chassis position (return-home target),
     * not an unexplored corridor. Its UNKNOWN state is standing-position
     * evidence and may be planned into; a general UNKNOWN goal may not.
     *
     * Off by default: only a caller that knows the goal is its own recorded
     * chassis position may opt in.
     */
    val allowUnknownGoal: Boolean = false,
    /**
     * Whether the goal cell may sit inside the inflation ring. A return-home
     * goal is a real standing position, often next to a wall; the approach path
     * to it still needs full clearance.
     */
    val goalExemptFromInflation: Boolean = false,
    /**
     * Greedy string-pulling over the raw cell path; purely cosmetic for
     * execution, but never a clearance shortcut: a jump must stay inside what
     * the raw path already proved traversable.
     */
    val smoothPath: Boolean = true,
    /**
     * Keep string pulling from trading away the planned clearance: a jump may
     * only enter a cell the SOFT cost field penalises if the raw path already
     * traverses that cell. Without it, one straight segment can cut through the
     * penalty ring A* deliberately went around, because line of sight is a
     * binary pass/fail. On by default; only a caller that explicitly wants
     * geometric-only string pulling turns it off. HARD mode has no penalty
     * field, so its smoothing is unaffected.
     */
    val costAwareSmoothing: Boolean = true,
    val allowDiagonalMoves: Boolean = true,
    /** Diagonal moves require both orthogonal neighbour cells to be free. */
    val noCornerCutting: Boolean = true,
    val limits: PlanLimits = PlanLimits(),
) {
    companion object {
        const val DEFAULT_ROBOT_RADIUS_M = 0.30
    }
}

/**
 * Concrete failure codes. A failed plan never returns a path and never
 * "snaps" the goal to a nearby free cell: the caller decides what to do.
 */
enum class PlanErrorCode {
    INVALID_REQUEST,
    OUT_OF_BOUNDS,
    START_IN_OBSTACLE,
    START_UNKNOWN,
    GOAL_IN_OBSTACLE,
    GOAL_UNKNOWN,
    UNREACHABLE,
    NO_PATH_WITHIN_LIMITS,
    /** Return-home only: no start pose was ever recorded. */
    NO_HOME,
}

sealed interface PlanResult {

    data class Success(
        val waypoints: List<PlannedWaypoint>,
        val pathLengthM: Double,
        val expandedCells: Int,
        val smoothed: Boolean,
    ) : PlanResult

    data class Failure(
        val code: PlanErrorCode,
        val detail: String,
        val expandedCells: Int = 0,
    ) : PlanResult
}

/**
 * Global A* planner over an occupancy grid with a configurable inflation layer.
 *
 * Safety boundary: a successful plan is a *route suggestion*, not a motion
 * permit. It never replaces STOP, the watchdog, ARM/ownership, speed limits or
 * `SafetyValidator`; and FREE evidence is never upgraded to a driving
 * credential here.
 */
class GlobalPathPlanner {

    fun plan(
        grid: OccupancyGrid,
        start: Pose2D,
        goal: WorldPoint,
        options: PlanOptions = PlanOptions(),
        dynamicObstacles: Collection<GridCell> = emptyList(),
    ): PlanResult {
        if (!start.isFinite || !goal.isFinite) {
            return PlanResult.Failure(PlanErrorCode.INVALID_REQUEST, "起点或目标坐标非有限")
        }
        if (!options.robotRadiusM.isFinite() || options.robotRadiusM < 0.0) {
            return PlanResult.Failure(PlanErrorCode.INVALID_REQUEST, "机器人半径非法")
        }
        if (options.limits.maxExpandedCells <= 0 || options.limits.maxPathCells <= 0) {
            return PlanResult.Failure(PlanErrorCode.INVALID_REQUEST, "搜索上限非法")
        }
        if (options.softHardFloorCells < 0) {
            return PlanResult.Failure(PlanErrorCode.INVALID_REQUEST, "SOFT 硬禁止层格数非法")
        }

        val startCell = grid.worldToCell(start.xM, start.yM)
            ?: return PlanResult.Failure(PlanErrorCode.OUT_OF_BOUNDS, "起点在栅格范围外")
        val goalCell = grid.worldToCell(goal.xM, goal.yM)
            ?: return PlanResult.Failure(PlanErrorCode.OUT_OF_BOUNDS, "目标在栅格范围外")

        val exemptRadiusCells = ceil(options.robotRadiusM / grid.resolutionM).toInt()
        val selfExemptCenters = ArrayList<GridCell>(2)
        if (options.startExemptFromInflation) selfExemptCenters += startCell
        if (options.goalExemptFromInflation) selfExemptCenters += goalCell
        val costmap = PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = options.robotRadiusM,
            overlay = dynamicObstacles,
            mode = options.inflationMode,
            softRadiusM = options.softInflationRadiusM,
            softCostWeight = options.softCostWeight,
            softHardFloorCells = options.softHardFloorCells,
            selfExemptCenters = selfExemptCenters,
            selfExemptRadiusCells = exemptRadiusCells,
        )
        val width = costmap.width
        val startIndex = startCell.y * width + startCell.x
        val goalIndex = goalCell.y * width + goalCell.x

        if (costmap.lethal[startIndex]) {
            return PlanResult.Failure(
                PlanErrorCode.START_IN_OBSTACLE,
                "起点格 (${startCell.x},${startCell.y}) 为占据",
            )
        }
        if (costmap.unknown[startIndex] && !options.unknownTraversable && !options.allowUnknownStart) {
            return PlanResult.Failure(
                PlanErrorCode.START_UNKNOWN,
                "起点格 (${startCell.x},${startCell.y}) 未观测",
            )
        }
        if (costmap.inflated[startIndex] && !options.startExemptFromInflation) {
            return PlanResult.Failure(
                PlanErrorCode.START_IN_OBSTACLE,
                "起点格 (${startCell.x},${startCell.y}) 在障碍膨胀半径内",
            )
        }

        if (startIndex == goalIndex) {
            val waypoint = waypointAt(grid, startCell.x, startCell.y)
            return PlanResult.Success(listOf(waypoint), 0.0, 0, false)
        }

        if (costmap.lethal[goalIndex]) {
            return PlanResult.Failure(
                PlanErrorCode.GOAL_IN_OBSTACLE,
                "目标格 (${goalCell.x},${goalCell.y}) 为占据",
            )
        }
        if (costmap.unknown[goalIndex] && !options.unknownTraversable && !options.allowUnknownGoal) {
            return PlanResult.Failure(
                PlanErrorCode.GOAL_UNKNOWN,
                "目标格 (${goalCell.x},${goalCell.y}) 未观测",
            )
        }
        if (costmap.inflated[goalIndex] && !options.goalExemptFromInflation) {
            return PlanResult.Failure(
                PlanErrorCode.GOAL_IN_OBSTACLE,
                "目标格 (${goalCell.x},${goalCell.y}) 在障碍膨胀半径内",
            )
        }

        fun canEnter(index: Int): Boolean =
            index == startIndex ||
                (index == goalIndex && options.goalExemptFromInflation) ||
                costmap.isFreeCell(options.unknownTraversable, index)

        val size = costmap.width * costmap.height
        val gScore = FloatArray(size) { Float.MAX_VALUE }
        val cameFrom = IntArray(size) { -1 }
        val closed = BooleanArray(size)
        val open = PriorityQueue<OpenNode>(compareBy({ it.priority }, { it.h }, { it.index }))

        fun heuristic(index: Int): Float {
            val dx = abs(index % width - goalCell.x).toFloat()
            val dy = abs(index / width - goalCell.y).toFloat()
            return if (options.allowDiagonalMoves) {
                max(dx, dy) + (SQRT_2 - 1.0f) * min(dx, dy)
            } else {
                dx + dy
            }
        }

        gScore[startIndex] = 0.0f
        open.add(OpenNode(startIndex, heuristic(startIndex), heuristic(startIndex)))
        var expanded = 0
        var reached = false

        while (open.isNotEmpty()) {
            val node = open.poll() ?: break
            if (closed[node.index]) continue
            closed[node.index] = true
            expanded++
            if (node.index == goalIndex) {
                reached = true
                break
            }
            if (expanded > options.limits.maxExpandedCells) {
                return PlanResult.Failure(
                    PlanErrorCode.NO_PATH_WITHIN_LIMITS,
                    "搜索扩展超过 ${options.limits.maxExpandedCells} 格",
                    expanded,
                )
            }
            val cx = node.index % width
            val cy = node.index / width
            for (move in MOVES_8) {
                val dx = move.first
                val dy = move.second
                if (!options.allowDiagonalMoves && dx != 0 && dy != 0) continue
                val nx = cx + dx
                val ny = cy + dy
                if (nx !in 0 until width || ny !in 0 until costmap.height) continue
                val next = ny * width + nx
                if (closed[next] || !canEnter(next)) continue
                if (options.noCornerCutting && dx != 0 && dy != 0) {
                    if (!canEnter(cy * width + nx) || !canEnter(ny * width + cx)) continue
                }
                val stepCost = if (dx != 0 && dy != 0) SQRT_2 else 1.0f
                val penalty = costmap.penalty?.get(next) ?: 1.0f
                val tentative = gScore[node.index] + stepCost * penalty
                if (tentative < gScore[next]) {
                    gScore[next] = tentative
                    cameFrom[next] = node.index
                    val h = heuristic(next)
                    open.add(OpenNode(next, tentative + h, h))
                }
            }
        }

        if (!reached) {
            return PlanResult.Failure(
                PlanErrorCode.UNREACHABLE,
                "起点到目标之间没有可通行路径",
                expanded,
            )
        }

        val cells = ArrayList<Int>()
        var cursor = goalIndex
        while (cursor != -1) {
            cells.add(cursor)
            cursor = cameFrom[cursor]
        }
        cells.reverse()
        if (cells.size > options.limits.maxPathCells) {
            return PlanResult.Failure(
                PlanErrorCode.NO_PATH_WITHIN_LIMITS,
                "路径格数 ${cells.size} 超过 ${options.limits.maxPathCells} 上限",
                expanded,
            )
        }

        val finalCells = if (options.smoothPath && cells.size > 2) {
            smooth(
                cells = cells,
                canEnter = ::canEnter,
                width = width,
                height = costmap.height,
                penalty = costmap.penalty,
                costAware = options.costAwareSmoothing,
            )
        } else {
            cells
        }
        val waypoints = finalCells.map { index ->
            waypointAt(grid, index % width, index / width)
        }
        var lengthM = 0.0
        for (i in 1 until waypoints.size) {
            val dx = waypoints[i].xM - waypoints[i - 1].xM
            val dy = waypoints[i].yM - waypoints[i - 1].yM
            lengthM += sqrt(dx * dx + dy * dy)
        }
        return PlanResult.Success(waypoints, lengthM, expanded, finalCells.size != cells.size)
    }

    /**
     * Single-source 8-connected Dijkstra over the same traversability rule as
     * [plan], returned as *path* distance in metres.
     *
     * Orthogonal steps cost 1.0 and diagonal steps 1.414, both scaled by the
     * grid resolution: the value at a cell is how far the chassis must drive to
     * get there, not the straight-line distance. Unreachable cells stay
     * +Infinity, so a finite value is the only reachability evidence this
     * function gives.
     *
     * The start cell is the source even when it is UNKNOWN or inside the
     * inflation ring (the chassis is standing there), exactly like [plan].
     * Diagonal steps still require both orthogonal neighbours, so a cell this
     * field calls reachable is one A* would also be willing to enter.
     *
     * The SOFT penalty field is deliberately not applied: this is distance, not
     * cost.
     */
    internal fun computeDistanceField(costmap: PlanCostmap, startCell: GridCell): FloatArray {
        val width = costmap.width
        val height = costmap.height
        val field = FloatArray(width * height) { Float.POSITIVE_INFINITY }
        if (startCell.x !in 0 until width || startCell.y !in 0 until height) return field
        val startIndex = startCell.y * width + startCell.x
        val closed = BooleanArray(field.size)
        val orthoM = costmap.resolutionM.toFloat()
        val diagonalM = orthoM * SQRT_2

        fun enterable(index: Int): Boolean =
            index == startIndex || costmap.isFreeCell(unknownTraversable = false, index)

        field[startIndex] = 0.0f
        val open = PriorityQueue<DistanceNode>(compareBy({ it.distanceM }, { it.index }))
        open.add(DistanceNode(startIndex, 0.0f))
        while (open.isNotEmpty()) {
            val node = open.poll() ?: break
            if (closed[node.index]) continue
            closed[node.index] = true
            val cx = node.index % width
            val cy = node.index / width
            for (move in MOVES_8) {
                val dx = move.first
                val dy = move.second
                val nx = cx + dx
                val ny = cy + dy
                if (nx !in 0 until width || ny !in 0 until height) continue
                val next = ny * width + nx
                if (closed[next] || !enterable(next)) continue
                val diagonal = dx != 0 && dy != 0
                if (diagonal && (!enterable(cy * width + nx) || !enterable(ny * width + cx))) continue
                val tentative = node.distanceM + if (diagonal) diagonalM else orthoM
                if (tentative < field[next]) {
                    field[next] = tentative
                    open.add(DistanceNode(next, tentative))
                }
            }
        }
        return field
    }

    private fun waypointAt(grid: OccupancyGrid, cellX: Int, cellY: Int): PlannedWaypoint {
        val x = grid.originXM + (cellX + 0.5) * grid.resolutionM
        val y = grid.originYM + (cellY + 0.5) * grid.resolutionM
        return PlannedWaypoint(x, y, cellX, cellY)
    }

    /**
     * Greedy string pull: from each anchor jump to the furthest cell with clear
     * line of sight.
     *
     * Line of sight alone is a *binary* test, so with the SOFT cost field it
     * would happily draw one straight segment through the penalty ring that A*
     * paid to avoid, throwing that clearance away. With [costAware] and a
     * penalty field, a jump may only enter a penalised cell that the raw path
     * already traverses: smoothing may shorten the route, never move it closer
     * to an obstacle than the search proved it needs to be. HARD mode has no
     * penalty field, so it keeps the pure geometric behaviour.
     */
    private fun smooth(
        cells: List<Int>,
        canEnter: (Int) -> Boolean,
        width: Int,
        height: Int,
        penalty: FloatArray?,
        costAware: Boolean,
    ): List<Int> {
        val rawPathMask = if (costAware && penalty != null) {
            val mask = BooleanArray(width * height)
            for (index in cells) mask[index] = true
            mask
        } else {
            null
        }
        val penaltyField = if (rawPathMask != null) penalty else null

        fun clears(index: Int): Boolean {
            if (!canEnter(index)) return false
            if (rawPathMask == null || penaltyField == null) return true
            return penaltyField[index] <= 1.0f || rawPathMask[index]
        }

        val out = ArrayList<Int>()
        var anchor = 0
        out.add(cells[0])
        while (anchor < cells.lastIndex) {
            var probe = cells.lastIndex
            var next = anchor + 1
            while (probe > anchor + 1) {
                if (lineOfSight(cells[anchor], cells[probe], ::clears, width, height)) {
                    next = probe
                    break
                }
                probe--
            }
            out.add(cells[next])
            anchor = next
        }
        return out
    }

    /**
     * Dense line sample (quarter-cell steps). A diagonal step additionally
     * requires both orthogonal intermediates, so a line never squeezes through
     * a corner where the robot would clip an occupied cell.
     */
    private fun lineOfSight(
        fromIndex: Int,
        toIndex: Int,
        canEnter: (Int) -> Boolean,
        width: Int,
        height: Int,
    ): Boolean {
        val fromX = fromIndex % width
        val fromY = fromIndex / width
        val toX = toIndex % width
        val toY = toIndex / width
        val steps = max(abs(toX - fromX), abs(toY - fromY)) * 4
        if (steps == 0) return true
        var previousX = fromX
        var previousY = fromY
        for (step in 1..steps) {
            val u = step.toDouble() / steps
            val x = (fromX + (toX - fromX) * u).roundToInt()
            val y = (fromY + (toY - fromY) * u).roundToInt()
            if (x !in 0 until width || y !in 0 until height) return false
            if (x != previousX && y != previousY) {
                if (previousY * width + x !in 0 until width * height) return false
                if (!canEnter(previousY * width + x) || !canEnter(y * width + previousX)) return false
            }
            if (!canEnter(y * width + x)) return false
            previousX = x
            previousY = y
        }
        return true
    }

    private data class OpenNode(val index: Int, val priority: Float, val h: Float)

    private data class DistanceNode(val index: Int, val distanceM: Float)

    private companion object {
        val SQRT_2 = sqrt(2.0).toFloat()
        val MOVES_8 = listOf(
            1 to 0, -1 to 0, 0 to 1, 0 to -1,
            1 to 1, 1 to -1, -1 to 1, -1 to -1,
        )
    }
}
