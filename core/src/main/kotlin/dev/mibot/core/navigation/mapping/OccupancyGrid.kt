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
    private val cellStamp = IntArray(width * height)
    private val cellHitStamp = IntArray(width * height)
    private var currentStamp = 0

    // Dual-layer dynamic overlay for saved maps (e.g. a saved static room base map):
    // staticBase stays immutable while dynamicLogOdds captures live scene changes with decay.
    private var staticBase: ByteArray? = null
    private var dynamicLogOdds: FloatArray? = null

    /** Monotonically incremented on every grid mutation; lets relocalizers cache likelihood fields. */
    var mutationVersion: Long = 0L
        private set

    val isDynamicOverlayEnabled: Boolean get() = staticBase != null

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

    fun logOddsAt(cellX: Int, cellY: Int): Float {
        val index = cellY * width + cellX
        val base = staticBase ?: return logOdds[index]
        val dyn = dynamicLogOdds ?: return logOdds[index]
        val baseVal = when (base[index].toInt()) {
            OCCUPIED_BYTE -> STATIC_BASE_OCCUPIED_LOG_ODDS
            FREE_BYTE -> STATIC_BASE_FREE_LOG_ODDS
            else -> 0f
        }
        return (baseVal + dyn[index]).coerceIn(minLogOdds, maxLogOdds)
    }

    fun stateAt(cellX: Int, cellY: Int): GridCellState {
        if (!inBounds(cellX, cellY)) return GridCellState.UNKNOWN
        val value = logOddsAt(cellX, cellY)
        return when {
            value >= occupiedThreshold -> GridCellState.OCCUPIED
            value <= freeThreshold -> GridCellState.FREE
            else -> GridCellState.UNKNOWN
        }
    }

    /**
     * Locks the current grid as an immutable static base layer (e.g. after loading a
     * saved static map) and routes subsequent sweep writes into a bounded, decaying
     * dynamic overlay so transient clutter or minor pose jitter cannot erode permanent
     * walls while real scene changes (moved chairs, opened doors) still show up.
     */
    fun enableDynamicOverlay() {
        staticBase = exportInt8()
        dynamicLogOdds = FloatArray(cellCount)
        mutationVersion++
    }

    /** Clears all dynamic overlay evidence while preserving the static base map. */
    fun clearDynamicOverlay() {
        dynamicLogOdds?.fill(0f)
        mutationVersion++
    }

    /** Returns the pristine static base int8 map if dynamic overlay is active, or current export. */
    fun exportStaticBaseInt8(): ByteArray = staticBase?.copyOf() ?: exportInt8()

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
        val stamp = nextStamp()
        val fullStep = resolutionM * 0.5
        val hitIndices = ArrayList<Int>(rangesM.size)
        val freeIndices = ArrayList<Int>(rangesM.size * 12)
        var rays = 0
        var outOfBounds = 0

        for (bin in rangesM.indices) {
            val range = rangesM[bin]
            if (!range.isFinite() || range <= 0.0) continue
            val bearing = bearingRad(bin)
            if (!bearing.isFinite()) continue
            rays++
            val truncated = range > maxRangeM
            val castRange = if (truncated) maxRangeM else range
            val worldAngle = pose.yawRad + bearing
            val dirX = cos(worldAngle)
            val dirY = sin(worldAngle)

            var previous = start
            var distance = fullStep
            var leftGrid = false
            val rayCells = ArrayList<GridCell>(min(512, (castRange / fullStep).toInt() + 2))
            while (distance <= castRange + 1e-9) {
                val cell = worldToCellUnbounded(
                    pose.xM + dirX * distance,
                    pose.yM + dirY * distance,
                )
                if (cell == null || !inBounds(cell.x, cell.y)) { leftGrid = true; break }
                if (cell != previous) {
                    rayCells.add(cell)
                    previous = cell
                }
                distance += fullStep
            }
            if (rayCells.isEmpty()) {
                if (leftGrid) outOfBounds++
                continue
            }
            if (leftGrid) outOfBounds++
            val hitIndex = if (!leftGrid && !truncated) rayCells.lastIndex else rayCells.size
            for (i in 0 until rayCells.size) {
                val cell = rayCells[i]
                val idx = cell.y * width + cell.x
                if (i == hitIndex) {
                    if (cellHitStamp[idx] != stamp) {
                        cellHitStamp[idx] = stamp
                        cellStamp[idx] = stamp
                        hitIndices.add(idx)
                    }
                } else if (cellStamp[idx] != stamp) {
                    cellStamp[idx] = stamp
                    freeIndices.add(idx)
                }
            }
        }
        return commitSweepUpdates(stamp, rays, outOfBounds, freeIndices, hitIndices)
    }

    /**
     * Integrates pre-processed chassis-frame beams (with [LidarMountExtrinsics]
     * and optional intra-sweep motion deskew applied), with per-sweep cell
     * deduplication where HIT takes precedence over MISS.
     */
    fun integrateBeams(
        pose: Pose2D,
        beams: List<DeskewedBeam>,
    ): MapUpdateStats {
        if (beams.isEmpty() || !pose.isFinite) return MapUpdateStats()
        if (worldToCell(pose.xM, pose.yM) == null) return MapUpdateStats()
        val stamp = nextStamp()
        val fullStep = resolutionM * 0.5
        val hitIndices = ArrayList<Int>(beams.size)
        val freeIndices = ArrayList<Int>(beams.size * 12)
        var rays = 0
        var outOfBounds = 0

        for (beam in beams) {
            val (ox, oy) = PoseMath.robotToWorld(pose, beam.originRobotX, beam.originRobotY)
            val (ex, ey) = PoseMath.robotToWorld(pose, beam.endpointRobotX, beam.endpointRobotY)
            val start = worldToCell(ox, oy) ?: continue
            val dx = ex - ox
            val dy = ey - oy
            val castRange = kotlin.math.hypot(dx, dy)
            if (!castRange.isFinite() || castRange <= 1e-6) continue
            rays++
            val dirX = dx / castRange
            val dirY = dy / castRange

            var previous = start
            var distance = fullStep
            var leftGrid = false
            val rayCells = ArrayList<GridCell>(min(512, (castRange / fullStep).toInt() + 2))
            while (distance <= castRange + 1e-9) {
                val cell = worldToCellUnbounded(ox + dirX * distance, oy + dirY * distance)
                if (cell == null || !inBounds(cell.x, cell.y)) { leftGrid = true; break }
                if (cell != previous) {
                    rayCells.add(cell)
                    previous = cell
                }
                distance += fullStep
            }
            if (rayCells.isEmpty()) {
                if (leftGrid) outOfBounds++
                continue
            }
            if (leftGrid) outOfBounds++
            val hitIndex = if (!leftGrid && !beam.truncated) rayCells.lastIndex else rayCells.size
            for (i in 0 until rayCells.size) {
                val cell = rayCells[i]
                val idx = cell.y * width + cell.x
                if (i == hitIndex) {
                    if (cellHitStamp[idx] != stamp) {
                        cellHitStamp[idx] = stamp
                        cellStamp[idx] = stamp
                        hitIndices.add(idx)
                    }
                } else if (cellStamp[idx] != stamp) {
                    cellStamp[idx] = stamp
                    freeIndices.add(idx)
                }
            }
        }
        return commitSweepUpdates(stamp, rays, outOfBounds, freeIndices, hitIndices)
    }

    private fun nextStamp(): Int {
        currentStamp++
        if (currentStamp == Int.MAX_VALUE) {
            cellStamp.fill(0)
            cellHitStamp.fill(0)
            currentStamp = 1
        }
        return currentStamp
    }

    private fun commitSweepUpdates(
        stamp: Int,
        rays: Int,
        outOfBounds: Int,
        freeIndices: ArrayList<Int>,
        hitIndices: ArrayList<Int>,
    ): MapUpdateStats {
        var freeCells = 0
        var occupiedCells = 0
        val dyn = dynamicLogOdds
        if (dyn != null) {
            // Gentle exponential decay on dynamic overlay so transient obstacles fade
            // once no longer observed, while the static base map remains intact.
            for (i in dyn.indices) {
                val v = dyn[i]
                if (v != 0f) {
                    val decayed = v * DYNAMIC_DECAY_PER_SWEEP
                    dyn[i] = if (kotlin.math.abs(decayed) < 0.02f) 0f else decayed
                }
            }
            for (idx in freeIndices) {
                if (cellHitStamp[idx] == stamp) continue
                dyn[idx] = (dyn[idx] + missLogOdds).coerceIn(DYNAMIC_MIN_LOG_ODDS, DYNAMIC_MAX_LOG_ODDS)
                freeCells++
            }
            for (idx in hitIndices) {
                dyn[idx] = (dyn[idx] + hitLogOdds).coerceIn(DYNAMIC_MIN_LOG_ODDS, DYNAMIC_MAX_LOG_ODDS)
                occupiedCells++
            }
        } else {
            for (idx in freeIndices) {
                if (cellHitStamp[idx] == stamp) continue
                logOdds[idx] = (logOdds[idx] + missLogOdds).coerceIn(minLogOdds, maxLogOdds)
                freeCells++
            }
            for (idx in hitIndices) {
                logOdds[idx] = (logOdds[idx] + hitLogOdds).coerceIn(minLogOdds, maxLogOdds)
                occupiedCells++
            }
        }
        if (freeCells > 0 || occupiedCells > 0) mutationVersion++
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
        if (logOddsAt(cellX, cellY) >= occupiedThreshold) return false
        val index = cellY * width + cellX
        val dyn = dynamicLogOdds
        if (dyn != null) {
            dyn[index] = (freeThreshold - 0.5f).coerceIn(DYNAMIC_MIN_LOG_ODDS, DYNAMIC_MAX_LOG_ODDS)
        } else {
            logOdds[index] = (freeThreshold - 0.5f).coerceIn(minLogOdds, maxLogOdds)
        }
        mutationVersion++
        return true
    }

    /**
     * Marks a single in-bounds cell as OCCUPIED (e.g. from tactile/bumper contact inference).
     * Writes into the dynamic overlay when active so static saved walls remain untouched.
     */
    fun markCellOccupied(cellX: Int, cellY: Int): Boolean {
        if (!inBounds(cellX, cellY)) return false
        val index = cellY * width + cellX
        val dyn = dynamicLogOdds
        if (dyn != null) {
            dyn[index] = (occupiedThreshold + 1.0f).coerceIn(DYNAMIC_MIN_LOG_ODDS, DYNAMIC_MAX_LOG_ODDS)
        } else {
            logOdds[index] = (occupiedThreshold + 1.0f).coerceIn(minLogOdds, maxLogOdds)
        }
        mutationVersion++
        return true
    }

    fun reset() {
        logOdds.fill(0f)
        staticBase = null
        dynamicLogOdds = null
        mutationVersion++
    }

    /** Fraction of all cells that have any evidence, 0.0..1.0. */
    fun observedFraction(): Double {
        var observed = 0
        if (staticBase != null) {
            for (y in 0 until height) for (x in 0 until width) {
                if (logOddsAt(x, y) != 0f) observed++
            }
        } else {
            for (value in logOdds) if (value != 0f) observed++
        }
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
        staticBase = null
        dynamicLogOdds = null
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
        mutationVersion++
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

        // Dual-layer dynamic overlay weights for saved maps:
        // static walls start at +2.4 (needs >=5 sustained clean misses to temporarily open
        // in RAM, preventing jitter erosion), while static FREE starts at -1.1 (new clutter
        // appears in 2-3 hits and decays cleanly when removed).
        const val STATIC_BASE_OCCUPIED_LOG_ODDS = 2.4f
        const val STATIC_BASE_FREE_LOG_ODDS = -1.1f
        const val DYNAMIC_MIN_LOG_ODDS = -3.0f
        const val DYNAMIC_MAX_LOG_ODDS = 3.0f
        const val DYNAMIC_DECAY_PER_SWEEP = 0.96f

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
