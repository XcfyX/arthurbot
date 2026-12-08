package dev.mibot.core.navigation.mapping

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Three-state occupancy for the Phase 1 map. This is evidence, not a
 * passability or motion gate: consumers must never treat a FREE cell as a
 * permission to drive.
 */
enum class GridCellState { UNKNOWN, FREE, OCCUPIED }

/** Counts produced by one sweep integration. */
data class MapUpdateStats(
    val rays: Int = 0,
    val raysOutOfBounds: Int = 0,
    val freeCells: Int = 0,
    val occupiedCells: Int = 0,
)

/**
 * 2D occupancy grid in an axis-aligned metric world frame.
 *
 * Cell (0,0) covers world `[originXM, originXM+resolution) × [originYM, originYM+resolution)`
 * — the map origin is a corner translation only; the grid is never rotated.
 * Persistent files per docs/contracts/system-contract.md §3 use
 * `occupancyEncoding = int8` with `-1 unknown / 0 free / 100 occupied`.
 *
 * Internally each cell stores clamped log-odds: 0 means never observed
 * (UNKNOWN). A miss only clears cells a ray actually crossed; a missing echo
 * (`NaN`) never clears anything. The robot's own cell is not overwritten.
 */
class OccupancyGrid(
    val width: Int,
    val height: Int,
    val resolutionM: Double = DEFAULT_RESOLUTION_M,
    val originXM: Double = 0.0,
    val originYM: Double = 0.0,
    val hitLogOdds: Float = DEFAULT_HIT_LOG_ODDS,
    val missLogOdds: Float = DEFAULT_MISS_LOG_ODDS,
    val minLogOdds: Float = DEFAULT_MIN_LOG_ODDS,
    val maxLogOdds: Float = DEFAULT_MAX_LOG_ODDS,
    val occupiedThreshold: Float = DEFAULT_OCCUPIED_THRESHOLD,
    val freeThreshold: Float = DEFAULT_FREE_THRESHOLD,
    val maxRangeM: Double = LIDAR_MAX_RANGE_M,
) {
    init {
        require(width in 1..4096 && height in 1..4096) { "grid must be 1..4096 cells per side" }
        require(width.toLong() * height.toLong() <= 16_000_000L) { "grid too large" }
        require(resolutionM.isFinite() && resolutionM in 0.02..1.0) {
            "resolution must be within 0.02..1.0 m"
        }
        require(originXM.isFinite() && originYM.isFinite())
        require(hitLogOdds > 0f && missLogOdds < 0f && minLogOdds < 0f && maxLogOdds > 0f)
        require(occupiedThreshold > 0f && freeThreshold < 0f)
    }

    private val logOdds = FloatArray(width * height)

    val cellCount: Int get() = width * height

    fun inBounds(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    /** World metres -> grid cell; null when outside the map or non-finite. */
    fun worldToCell(worldXM: Double, worldYM: Double): GridCell? {
        if (!worldXM.isFinite() || !worldYM.isFinite()) return null
        val cx = floor((worldXM - originXM) / resolutionM).toInt()
        val cy = floor((worldYM - originYM) / resolutionM).toInt()
        return if (inBounds(cx, cy)) GridCell(cx, cy) else null
    }

    /** World metres -> grid cell, ignoring bounds (used for ray tracing). */
    fun worldToCellUnbounded(worldXM: Double, worldYM: Double): GridCell? {
        if (!worldXM.isFinite() || !worldYM.isFinite()) return null
        return GridCell(
            floor((worldXM - originXM) / resolutionM).toInt(),
            floor((worldYM - originYM) / resolutionM).toInt(),
        )
    }

    fun cellCenterWorld(cellX: Int, cellY: Int): Pair<Double, Double> =
        Pair(originXM + (cellX + 0.5) * resolutionM, originYM + (cellY + 0.5) * resolutionM)

    fun logOddsAt(cellX: Int, cellY: Int): Float = logOdds[cellY * width + cellX]

    fun stateAt(cellX: Int, cellY: Int): GridCellState {
        if (!inBounds(cellX, cellY)) return GridCellState.UNKNOWN
        val value = logOdds[cellY * width + cellX]
        return when {
            value >= occupiedThreshold -> GridCellState.OCCUPIED
            value <= freeThreshold -> GridCellState.FREE
            else -> GridCellState.UNKNOWN
        }
    }

    /** Same three states as the persistent int8 encoding. */
    fun encodedValueAt(cellX: Int, cellY: Int): Int = when (stateAt(cellX, cellY)) {
        GridCellState.OCCUPIED -> OCCUPIED_BYTE
        GridCellState.FREE -> FREE_BYTE
        GridCellState.UNKNOWN -> UNKNOWN_BYTE
    }

    /**
     * Marks the cells one range sweep actually observed.
     *
     * `bearingRad(bin)` is the robot-frame bearing of that bin. Rays longer
     * than [maxRangeM] are truncated and clear cells without claiming a hit;
     * rays whose endpoint falls outside the grid clear only the in-bounds
     * prefix. A cell may be updated by many rays in one sweep; the counters
     * report mutations, not distinct cells.
     */
    fun integrateRangeSweep(
        pose: Pose2D,
        rangesM: DoubleArray?,
        bearingRad: (Int) -> Double = { bin: Int -> Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin) },
        maxRangeM: Double = this.maxRangeM,
    ): MapUpdateStats {
        if (rangesM == null || !pose.isFinite) return MapUpdateStats()
        val start = worldToCell(pose.xM, pose.yM) ?: return MapUpdateStats()
        var rays = 0
        var outOfBounds = 0
        var freeCells = 0
        var occupiedCells = 0

        val fullStep = resolutionM * 0.5
        for (bin in rangesM.indices) {
            val range = rangesM[bin]
            if (!range.isFinite() || range <= 0.0) continue
            rays++
            val truncated = range > maxRangeM
            val castRange = if (truncated) maxRangeM else range
            val bearing = bearingRad(bin)
            if (!bearing.isFinite()) continue
            val worldAngle = pose.yawRad + bearing
            val dirX = cos(worldAngle)
            val dirY = sin(worldAngle)

            val cells = ArrayList<GridCell>(min(512, (castRange / fullStep).toInt() + 2))
            var previous = start
            var distance = fullStep
            var leftGrid = false
            while (distance <= castRange + 1e-9) {
                val cell = worldToCellUnbounded(
                    pose.xM + dirX * distance,
                    pose.yM + dirY * distance,
                )
                if (cell == null) { leftGrid = true; break }
                if (!inBounds(cell.x, cell.y)) { leftGrid = true; break }
                if (cell != previous) {
                    cells.add(cell)
                    previous = cell
                }
                distance += fullStep
            }
            if (cells.isEmpty()) {
                // Endpoint collapsed onto the robot cell: no evidence either way.
                if (leftGrid) outOfBounds++
                continue
            }
            if (leftGrid) outOfBounds++
            val lastIndex = cells.lastIndex
            // The last cell is a hit only when the ray reached a real echo
            // inside the grid and this sample was not truncated at max range.
            val hitIndex = if (!leftGrid && !truncated) lastIndex else cells.size
            for (i in 0 until cells.size) {
                val cell = cells[i]
                val delta = if (i == hitIndex) hitLogOdds else missLogOdds
                val index = cell.y * width + cell.x
                val next = (logOdds[index] + delta).coerceIn(minLogOdds, maxLogOdds)
                logOdds[index] = next
                if (i == hitIndex) occupiedCells++ else freeCells++
            }
        }
        return MapUpdateStats(rays, outOfBounds, freeCells, occupiedCells)
    }

    /**
     * Records a chassis standing cell as FREE.
     *
     * The mapper never writes the robot's own cell (no ray observes the space
     * the body occupies), which leaves the departure cell UNKNOWN and makes a
     * return-home plan fail on its own goal. This writes that one cell from
     * position knowledge, not from a sensor ray: it is a standing-position
     * claim, not evidence that a corridor is clear.
     *
     * Occupied evidence is never overwritten — a standing claim must not erase
     * a measured obstacle.
     *
     * @return true when the cell was inside the grid and became FREE.
     */
    fun markStandingCellFree(cellX: Int, cellY: Int): Boolean {
        if (!inBounds(cellX, cellY)) return false
        val index = cellY * width + cellX
        if (logOdds[index] >= occupiedThreshold) return false
        logOdds[index] = (freeThreshold - 0.5f).coerceIn(minLogOdds, maxLogOdds)
        return true
    }

    fun reset() { logOdds.fill(0f) }

    /** Fraction of all cells that have any evidence, 0.0..1.0. */
    fun observedFraction(): Double {
        var observed = 0
        for (value in logOdds) if (value != 0f) observed++
        return if (cellCount == 0) 0.0 else observed.toDouble() / cellCount
    }

    /** MBT-MAP/1 body: row-major int8, -1 unknown / 0 free / 100 occupied. */
    fun exportInt8(): ByteArray {
        val out = ByteArray(cellCount)
        for (y in 0 until height) for (x in 0 until width) {
            out[y * width + x] = encodedValueAt(x, y).toByte()
        }
        return out
    }

    /** Replaces cell log-odds from an MBT-MAP/1 int8 body; same dimensions required. */
    fun importInt8(payload: ByteArray) {
        require(payload.size == cellCount) { "payload must be ${cellCount} bytes, got ${payload.size}" }
        for (y in 0 until height) for (x in 0 until width) {
            val byte = payload[y * width + x].toInt()
            val value = when (byte) {
                UNKNOWN_BYTE -> 0f
                FREE_BYTE -> (freeThreshold - 0.5f).coerceIn(minLogOdds, maxLogOdds)
                OCCUPIED_BYTE -> (occupiedThreshold + 0.5f).coerceIn(minLogOdds, maxLogOdds)
                else -> throw IllegalArgumentException("invalid occupancy byte $byte at ($x,$y)")
            }
            logOdds[y * width + x] = value
        }
    }

    companion object {
        const val DEFAULT_RESOLUTION_M = 0.05
        const val DEFAULT_HIT_LOG_ODDS = 0.9f
        const val DEFAULT_MISS_LOG_ODDS = -0.4f
        const val DEFAULT_MIN_LOG_ODDS = -4.0f
        const val DEFAULT_MAX_LOG_ODDS = 4.0f
        // One observed hit already crosses OCCUPIED and one miss crosses FREE; later
        // evidence accumulates and can flip the cell, which is what log-odds is for.
        const val DEFAULT_OCCUPIED_THRESHOLD = 0.8f
        const val DEFAULT_FREE_THRESHOLD = -0.3f

        const val UNKNOWN_BYTE = -1
        const val FREE_BYTE = 0
        const val OCCUPIED_BYTE = 100

        fun fromInt8(
            payload: ByteArray,
            width: Int,
            height: Int,
            resolutionM: Double = DEFAULT_RESOLUTION_M,
            originXM: Double = 0.0,
            originYM: Double = 0.0,
        ): OccupancyGrid {
            val grid = OccupancyGrid(width, height, resolutionM, originXM, originYM)
            grid.importInt8(payload)
            return grid
        }
    }
}
