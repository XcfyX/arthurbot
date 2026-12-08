package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * A frozen planning view of one occupancy grid plus an optional dynamic
 * obstacle overlay (obstacles the lidar saw but the persistent map does not
 * carry yet).
 *
 * It is deliberately separate from [OccupancyGrid]: a plan reads a snapshot
 * while the mapper keeps integrating sweeps, and a lidar-detected obstacle
 * never gets written into the evidence map just to make a plan work.
 *
 * The three masks mean different things and callers must not conflate them:
 *  - [lethal]: occupied evidence or a dynamic overlay cell. Never traversable.
 *  - [inflated]: the hard-forbidden ring around a lethal cell. In HARD mode it
 *    is the configured robot radius; in SOFT mode it is the (smaller, default
 *    one-cell) standoff floor below. A planning standoff, not a motion permit.
 *    The chassis' own footprint disk around a standing cell it already occupies
 *    (its current start, or the return-home goal) is exempt: that space is the
 *    robot, not free floor it still has to prove.
 *  - [unknown]: never observed. Not FREE; treated as blocked unless the
 *    caller explicitly opts into unknown traversal.
 */
internal class PlanCostmap(
    val width: Int,
    val height: Int,
    /** Cell size of the grid this costmap was built from; distance fields report metres. */
    val resolutionM: Double,
    val lethal: BooleanArray,
    val inflated: BooleanArray,
    val unknown: BooleanArray,
    /**
     * Optional per-cell traversal multiplier from SOFT inflation; null = none.
     *
     * The penalty is a preference, never a permission: SOFT mode still keeps
     * [inflated] as a hard floor (see [PlanCostmapBuilder.build]), so a
     * favourable cost trade can never route the chassis through the standoff
     * ring. The multiplier only decides how much further away is better.
     */
    val penalty: FloatArray?,
)

/** Which cells are traversable under this plan's options. */
internal fun PlanCostmap.isFreeCell(unknownTraversable: Boolean, index: Int): Boolean =
    !lethal[index] && !inflated[index] && (unknownTraversable || !unknown[index])

internal object PlanCostmapBuilder {

    fun build(
        grid: OccupancyGrid,
        robotRadiusM: Double,
        overlay: Collection<GridCell>,
        mode: InflationMode,
        softRadiusM: Double,
        softCostWeight: Double,
        /**
         * SOFT mode's hard standoff floor, in cells, measured from lethal cells
         * with the same inscribed-disk convention as HARD inflation. Cells in
         * this ring are never enterable even though SOFT mode otherwise only
         * raises cost; the cost ring further out is a preference ("further away
         * is cheaper"), not the only thing keeping the chassis off an obstacle.
         *
         * 1 by default: at least the cells orthogonally touching an obstacle are
         * hard-banned, which matches "a plan never drives along the obstacle
         * face". 0 disables the floor and is an explicit opt-out; it restores
         * cost-only SOFT behaviour for callers that knowingly squeeze through a
         * gap narrower than the standoff.
         */
        softHardFloorCells: Int = DEFAULT_SOFT_HARD_FLOOR_CELLS,
        /**
         * Cells whose own footprint disk must stay free of inflation: the
         * chassis' current cell and/or a return-home standing cell. Inflation is
         * not allowed to cover the disk of [selfExemptRadiusCells] around any of
         * them: the robot already occupies that space, so an obstacle just
         * outside its body must not inflate back over its own escape cells.
         * Lethal cells are never cleared by this exemption.
         */
        selfExemptCenters: List<GridCell> = emptyList(),
        selfExemptRadiusCells: Int = 0,
    ): PlanCostmap {
        val w = grid.width
        val h = grid.height
        val lethal = BooleanArray(w * h)
        val unknown = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val index = y * w + x
                when (grid.stateAt(x, y)) {
                    GridCellState.OCCUPIED -> lethal[index] = true
                    GridCellState.UNKNOWN -> unknown[index] = true
                    GridCellState.FREE -> Unit
                }
            }
        }
        for (cell in overlay) {
            if (grid.inBounds(cell.x, cell.y)) lethal[cell.y * w + cell.x] = true
        }

        val inflated = BooleanArray(w * h)
        val radiusCells = ceil(robotRadiusM / grid.resolutionM).toInt()
        // The robot's own inflatable footprint: inflation must not cover it,
        // otherwise a close echo inflates back over the chassis and no first
        // step (not even backwards) can be planned. Lethal cells stay lethal.
        val exemptRadius = selfExemptRadiusCells.coerceAtLeast(0)
        fun insideSelfFootprint(x: Int, y: Int): Boolean {
            if (exemptRadius <= 0 || selfExemptCenters.isEmpty()) return false
            for (origin in selfExemptCenters) {
                val dx = (x - origin.x).toDouble()
                val dy = (y - origin.y).toDouble()
                if (dx * dx + dy * dy <= exemptRadius.toDouble() * exemptRadius.toDouble()) return true
            }
            return false
        }
        // The hard-forbidden ring: the robot radius in HARD mode, the minimal
        // standoff floor in SOFT mode. Without the latter, SOFT mode has no
        // hard-banned cell at all and a cheap-enough cost trade can drive the
        // chassis along the obstacle face.
        val hardRingCells = when (mode) {
            InflationMode.HARD -> radiusCells
            InflationMode.SOFT -> softHardFloorCells.coerceAtLeast(0)
        }
        if (hardRingCells > 0) {
            val offsets = diskOffsets(hardRingCells)
            for (index in lethal.indices) {
                if (!lethal[index]) continue
                val cx = index % w
                val cy = index / w
                for (offset in offsets) {
                    val nx = cx + offset.first
                    val ny = cy + offset.second
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    if (insideSelfFootprint(nx, ny)) continue
                    inflated[ny * w + nx] = true
                }
            }
        }

        var penalty: FloatArray? = null
        if (mode == InflationMode.SOFT) {
            val softM = if (softRadiusM > 0.0) softRadiusM else robotRadiusM
            val softCells = ceil(softM / grid.resolutionM).toInt()
            if (softCells > 0) {
                val dist = IntArray(w * h) { Int.MAX_VALUE }
                val queue = ArrayDeque<Int>()
                for (index in lethal.indices) {
                    if (lethal[index]) {
                        dist[index] = 0
                        queue.addLast(index)
                    }
                }
                // Uniform-step 8-neighbour BFS: an approximation, not a euclidean
                // distance transform, which is enough for a cost hint.
                while (queue.isNotEmpty()) {
                    val current = queue.removeFirst()
                    val steps = dist[current]
                    if (steps >= softCells) continue
                    val cx = current % w
                    val cy = current / w
                    for (offset in NEIGHBOURS_8) {
                        val nx = cx + offset.first
                        val ny = cy + offset.second
                        if (nx !in 0 until w || ny !in 0 until h) continue
                        val next = ny * w + nx
                        if (dist[next] != Int.MAX_VALUE) continue
                        dist[next] = steps + 1
                        queue.addLast(next)
                    }
                }
                penalty = FloatArray(w * h) { 1.0f }
                for (index in dist.indices) {
                    val steps = dist[index]
                    if (steps == 0) {
                        continue
                    }
                    if (steps <= softCells) {
                        penalty[index] = 1.0f + softCostWeight.toFloat() *
                            (1.0f - steps.toFloat() / softCells.toFloat())
                    }
                }
            }
        }

        return PlanCostmap(w, h, grid.resolutionM, lethal, inflated, unknown, penalty)
    }

    /** Cells whose centre lies within `radiusCells` of the centre (inscribed disk). */
    private fun diskOffsets(radiusCells: Int): List<Pair<Int, Int>> {
        val offsets = ArrayList<Pair<Int, Int>>()
        val limit = radiusCells.toDouble()
        for (dy in -radiusCells..radiusCells) {
            for (dx in -radiusCells..radiusCells) {
                if (hypot(dx.toDouble(), dy.toDouble()) <= limit + 1e-9) offsets.add(dx to dy)
            }
        }
        return offsets
    }

    private val NEIGHBOURS_8 = listOf(
        1 to 0, -1 to 0, 0 to 1, 0 to -1,
        1 to 1, 1 to -1, -1 to 1, -1 to -1,
    )

    /** One cell: the obstacle surface itself is never a plan cell in any mode. */
    const val DEFAULT_SOFT_HARD_FLOOR_CELLS = 1
}
