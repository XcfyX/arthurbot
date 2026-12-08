package dev.mibot.core.navigation

import java.util.PriorityQueue
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/** Pure local A*; only cells with fresh, explicit FREE evidence can be traversed. */
data class LocalGridWaypoint(val xM: Double, val yM: Double)

class LocalGridPlanner(private val grid: RollingLocalGrid) {
    private data class Cell(val x: Int, val y: Int)
    private data class Open(val cell: Cell, val score: Double)
    private val offsets = listOf(
        Cell(1, 0), Cell(-1, 0), Cell(0, 1), Cell(0, -1),
        Cell(1, 1), Cell(1, -1), Cell(-1, 1), Cell(-1, -1),
    )

    /**
     * Robot footprint is conservatively approximated by a circle. A real chassis
     * polygon and trajectory sweep are separate checks before ESP commands.
     * Returns null when either endpoint or a needed corridor is UNKNOWN.
     */
    fun plan(
        start: LocalGridWaypoint,
        goal: LocalGridWaypoint,
        nowMs: Long,
        epoch: String,
        footprintRadiusM: Double,
        /** Allow a reachable, observed-free partial endpoint when the goal is not yet mapped. */
        allowPartialGoal: Boolean = false,
    ): List<LocalGridWaypoint>? {
        require(footprintRadiusM.isFinite() && footprintRadiusM in 0.0..1.0)
        if (epoch.isBlank() || grid.epoch != epoch || nowMs < 0) return null
        fun cell(point: LocalGridWaypoint): Cell? {
            if (!point.xM.isFinite() || !point.yM.isFinite() ||
                point.xM !in -100_000.0..100_000.0 || point.yM !in -100_000.0..100_000.0) return null
            return Cell(floor(point.xM / grid.cellSizeM).toInt(), floor(point.yM / grid.cellSizeM).toInt())
        }
        val origin = cell(start) ?: return null
        val target = cell(goal) ?: return null
        val radiusCells = ceil(footprintRadiusM / grid.cellSizeM).toInt()
        val checked = HashMap<Cell, Boolean>()
        // Only the ground already beneath the chassis can be UNKNOWN; outside
        // that footprint every footprint-padded cell still requires visible FREE.
        fun insideStandingFootprint(x: Double, y: Double) =
            hypot(x - start.xM, y - start.yM) <= footprintRadiusM * 1.5
        fun free(c: Cell): Boolean = checked.getOrPut(c) {
            for (dx in -radiusCells..radiusCells) for (dy in -radiusCells..radiusCells) {
                if (dx * dx + dy * dy > radiusCells * radiusCells) continue
                val x = (c.x + dx + .5) * grid.cellSizeM
                val y = (c.y + dy + .5) * grid.cellSizeM
                when (grid.sample(x, y, nowMs, epoch).state) {
                    LocalCellState.FREE -> Unit
                    LocalCellState.UNKNOWN -> if (!insideStandingFootprint(x, y)) return@getOrPut false
                    LocalCellState.BLOCKED -> return@getOrPut false
                }
            }
            true
        }
        // An occupied origin is known by actual chassis position, not a floor ray.
        // An observed BLOCKED tile under it still refuses planning.
        fun standable(c: Cell) =
            grid.sample((c.x + .5) * grid.cellSizeM, (c.y + .5) * grid.cellSizeM,
                nowMs, epoch).state != LocalCellState.BLOCKED
        if (!standable(origin) || (!allowPartialGoal && !free(target))) return null
        if (origin == target) return listOf(center(target))
        val initialRemaining = heuristic(origin, target)
        var closestReachable = origin
        var closestRemaining = initialRemaining
        val open = PriorityQueue<Open>(compareBy { it.score })
        val distance = HashMap<Cell, Double>()
        val previous = HashMap<Cell, Cell>()
        val closed = HashSet<Cell>()
        distance[origin] = 0.0
        open.add(Open(origin, heuristic(origin, target)))
        val limit = grid.widthCells * grid.heightCells
        fun pathTo(last: Cell): List<LocalGridWaypoint> {
            val result = ArrayList<LocalGridWaypoint>()
            var cursor = last
            while (true) {
                result.add(center(cursor))
                cursor = previous[cursor] ?: break
            }
            return result.asReversed()
        }
        while (open.isNotEmpty() && closed.size <= limit) {
            val current = open.poll().cell
            if (!closed.add(current)) continue
            if (current == target) return pathTo(current)
            val remaining = heuristic(current, target)
            if (remaining < closestRemaining) {
                closestRemaining = remaining
                closestReachable = current
            }
            for (step in offsets) {
                val next = Cell(current.x + step.x, current.y + step.y)
                if (next in closed || !free(next)) continue
                // Diagonals must not pass between blocked/UNKNOWN adjacent cells.
                if (step.x != 0 && step.y != 0 &&
                    (!free(Cell(current.x + step.x, current.y)) ||
                        !free(Cell(current.x, current.y + step.y)))) continue
                val moveCost = if (step.x == 0 || step.y == 0) 1.0 else 1.41421356237
                val newCost = distance.getValue(current) + moveCost
                if (newCost < (distance[next] ?: Double.POSITIVE_INFINITY)) {
                    distance[next] = newCost
                    previous[next] = current
                    open.add(Open(next, newCost + heuristic(next, target)))
                }
            }
        }
        // A tiny body-footprint bubble is not a traversable route; progress
        // must exceed 15 cm along a path of verified FREE, footprint-checked cells.
        return if (allowPartialGoal && closestRemaining <= initialRemaining - 1.5 &&
            closestReachable != origin) pathTo(closestReachable) else null
    }

    private fun center(c: Cell) = LocalGridWaypoint((c.x + .5) * grid.cellSizeM, (c.y + .5) * grid.cellSizeM)
    private fun heuristic(from: Cell, to: Cell) = hypot((to.x - from.x).toDouble(), (to.y - from.y).toDouble())
}
