package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Dual-time-scale persistence configuration for lifelong indoor mapping.
 *
 * Solves the "temporary clutter baked into the first scan" problem:
 * - Permanent walls / furniture accumulate high [persistence] across visits and sessions.
 * - Temporary objects (backpacks, boxes, pulled-out chairs) have low persistence; when
 *   cleanly pierced by FREE rays while localization is LOCKED, their occupied log-odds
 *   are actively carved out at an accelerated rate so they never stay as ghost walls.
 */
data class PersistenceMapConfig(
    val hitLogOdds: Float = OccupancyGrid.DEFAULT_HIT_LOG_ODDS,
    val missLogOdds: Float = OccupancyGrid.DEFAULT_MISS_LOG_ODDS,
    val transientEraseMultiplier: Float = 2.5f,
    val minLogOdds: Float = OccupancyGrid.DEFAULT_MIN_LOG_ODDS,
    val maxLogOdds: Float = OccupancyGrid.DEFAULT_MAX_LOG_ODDS,
    val occupiedThreshold: Float = OccupancyGrid.DEFAULT_OCCUPIED_THRESHOLD,
    val freeThreshold: Float = OccupancyGrid.DEFAULT_FREE_THRESHOLD,
    /** Minimum consecutive/cumulative structural hits before a cell is treated as permanent wall. */
    val structuralHitThreshold: Int = 8,
    /** Clean ray-pierces required while LOCKED to demote a low-persistence transient obstacle. */
    val transientErasePierces: Int = 3,
    /** Rolling healthy snapshots retained for instant rollback if a session ever degrades. */
    val maxRollingSnapshots: Int = 3,
)

/** One immutable verified snapshot in the rolling rollback ring. */
data class MapVersionSnapshot(
    val versionId: Long,
    val timestampMs: Long,
    val label: String,
    val width: Int,
    val height: Int,
    val resolutionM: Double,
    val originXM: Double,
    val originYM: Double,
    val cellsInt8: ByteArray,
    val structuralMask: BooleanArray,
)

/**
 * Lifelong persistence-weighted occupancy map with active temporary-object erasure
 * and a rolling 3-version verified snapshot ring.
 */
class PersistenceOccupancyGrid(
    val width: Int,
    val height: Int,
    val resolutionM: Double = OccupancyGrid.DEFAULT_RESOLUTION_M,
    val originXM: Double = -(width / 2.0) * resolutionM,
    val originYM: Double = -(height / 2.0) * resolutionM,
    val config: PersistenceMapConfig = PersistenceMapConfig(),
) {
    private val cellCount = width * height
    private val logOdds = FloatArray(cellCount)
    private val hitCounts = IntArray(cellCount)
    private val cleanPierceStreak = IntArray(cellCount)
    private val stamp = IntArray(cellCount)
    private val hitStamp = IntArray(cellCount)
    private var currentStamp = 0

    private val snapshots = ArrayDeque<MapVersionSnapshot>(config.maxRollingSnapshots + 1)
    private var nextVersionId = 1L

    var mutationVersion: Long = 0L
        private set

    fun inBounds(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    fun worldToCell(xM: Double, yM: Double): GridCell? {
        if (!xM.isFinite() || !yM.isFinite()) return null
        val gx = kotlin.math.floor((xM - originXM) / resolutionM).toInt()
        val gy = kotlin.math.floor((yM - originYM) / resolutionM).toInt()
        return if (inBounds(gx, gy)) GridCell(gx, gy) else null
    }

    fun stateAt(x: Int, y: Int): GridCellState {
        if (!inBounds(x, y)) return GridCellState.UNKNOWN
        val v = logOdds[y * width + x]
        return when {
            v >= config.occupiedThreshold -> GridCellState.OCCUPIED
            v <= config.freeThreshold -> GridCellState.FREE
            else -> GridCellState.UNKNOWN
        }
    }

    /** True only for high-persistence structural walls/furniture (preferred reference for relocalization). */
    fun isStructuralOccupied(x: Int, y: Int): Boolean {
        if (!inBounds(x, y)) return false
        val idx = y * width + x
        return logOdds[idx] >= config.occupiedThreshold && hitCounts[idx] >= config.structuralHitThreshold
    }

    fun hitCountAt(x: Int, y: Int): Int = if (inBounds(x, y)) hitCounts[y * width + x] else 0

    /**
     * Integrates deskewed beams into the persistence grid.
     *
     * When [highConfidenceLocked] is true (e.g. `RelocLockState.LOCKED`), rays cleanly
     * piercing low-persistence occupied cells actively carve out removed temporary clutter.
     */
    fun integrateBeams(
        pose: Pose2D,
        beams: List<DeskewedBeam>,
        highConfidenceLocked: Boolean = true,
    ): MapUpdateStats {
        if (beams.isEmpty() || !pose.isFinite || worldToCell(pose.xM, pose.yM) == null) {
            return MapUpdateStats()
        }
        val st = nextStamp()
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
            val castRange = hypot(dx, dy)
            if (!castRange.isFinite() || castRange <= 1e-6) continue
            rays++
            val dirX = dx / castRange
            val dirY = dy / castRange

            var prev = start
            var dist = fullStep
            var leftGrid = false
            val rayCells = ArrayList<GridCell>(min(512, (castRange / fullStep).toInt() + 2))
            while (dist <= castRange + 1e-9) {
                val gx = kotlin.math.floor((ox + dirX * dist - originXM) / resolutionM).toInt()
                val gy = kotlin.math.floor((oy + dirY * dist - originYM) / resolutionM).toInt()
                if (!inBounds(gx, gy)) {
                    leftGrid = true
                    break
                }
                val cell = GridCell(gx, gy)
                if (cell != prev) {
                    rayCells.add(cell)
                    prev = cell
                }
                dist += fullStep
            }
            if (!leftGrid) {
                val endCell = worldToCell(ex, ey)
                if (endCell == null) {
                    leftGrid = true
                } else if (endCell != prev) {
                    rayCells.add(endCell)
                }
            }
            if (rayCells.isEmpty()) {
                if (leftGrid) outOfBounds++
                continue
            }
            if (leftGrid) outOfBounds++
            val hitIdx = if (!leftGrid && !beam.truncated) rayCells.lastIndex else rayCells.size
            for (i in 0 until rayCells.size) {
                val c = rayCells[i]
                val idx = c.y * width + c.x
                if (i == hitIdx) {
                    if (hitStamp[idx] != st) {
                        hitStamp[idx] = st
                        stamp[idx] = st
                        hitIndices.add(idx)
                    }
                } else if (stamp[idx] != st) {
                    stamp[idx] = st
                    freeIndices.add(idx)
                }
            }
        }

        var freeUpdated = 0
        var occUpdated = 0
        for (idx in freeIndices) {
            if (hitStamp[idx] == st) continue
            val wasOccupied = logOdds[idx] >= config.occupiedThreshold
            val isStructural = hitCounts[idx] >= config.structuralHitThreshold
            if (wasOccupied && highConfidenceLocked) {
                cleanPierceStreak[idx]++
                val delta = if (!isStructural && cleanPierceStreak[idx] >= config.transientErasePierces) {
                    // Active temporary-object erasure: cleanly pierced clutter is demoted quickly.
                    hitCounts[idx] = (hitCounts[idx] - 2).coerceAtLeast(0)
                    config.missLogOdds * config.transientEraseMultiplier
                } else if (isStructural && cleanPierceStreak[idx] >= config.transientErasePierces * 3) {
                    // Even a previously structural object (e.g. a moved desk) eventually adapts
                    // after sustained multi-frame clean piercing while LOCKED.
                    hitCounts[idx] = (hitCounts[idx] - 1).coerceAtLeast(0)
                    config.missLogOdds
                } else {
                    config.missLogOdds * 0.5f
                }
                logOdds[idx] = (logOdds[idx] + delta).coerceIn(config.minLogOdds, config.maxLogOdds)
            } else {
                logOdds[idx] = (logOdds[idx] + config.missLogOdds).coerceIn(config.minLogOdds, config.maxLogOdds)
            }
            freeUpdated++
        }
        for (idx in hitIndices) {
            cleanPierceStreak[idx] = 0
            hitCounts[idx] = (hitCounts[idx] + 1).coerceAtMost(10_000)
            logOdds[idx] = (logOdds[idx] + config.hitLogOdds).coerceIn(config.minLogOdds, config.maxLogOdds)
            occUpdated++
        }
        if (freeUpdated > 0 || occUpdated > 0) mutationVersion++
        return MapUpdateStats(rays, outOfBounds, freeUpdated, occUpdated)
    }

    /** Exports the full live grid (walls + current obstacles) as a standard [OccupancyGrid]. */
    fun toOccupancyGrid(): OccupancyGrid {
        val out = OccupancyGrid(width, height, resolutionM, originXM, originYM)
        out.importInt8(exportInt8(structuralOnly = false))
        return out
    }

    /**
     * Exports a structural-only [OccupancyGrid] containing high-persistence walls/furniture
     * plus known FREE space, filtering out low-persistence transient clutter for relocalization.
     */
    fun toStructuralRelocGrid(): OccupancyGrid {
        val out = OccupancyGrid(width, height, resolutionM, originXM, originYM)
        out.importInt8(exportInt8(structuralOnly = true))
        return out
    }

    fun exportInt8(structuralOnly: Boolean = false): ByteArray {
        val out = ByteArray(cellCount)
        for (i in 0 until cellCount) {
            val v = logOdds[i]
            out[i] = when {
                v >= config.occupiedThreshold -> {
                    if (!structuralOnly || hitCounts[i] >= config.structuralHitThreshold) {
                        OccupancyGrid.OCCUPIED_BYTE.toByte()
                    } else {
                        OccupancyGrid.UNKNOWN_BYTE.toByte()
                    }
                }
                v <= config.freeThreshold -> OccupancyGrid.FREE_BYTE.toByte()
                else -> OccupancyGrid.UNKNOWN_BYTE.toByte()
            }
        }
        return out
    }

    /** Seeds from an existing MBT-MAP/1 int8 map; initial walls start at moderate hit count so moved items can still evolve. */
    fun importFromOccupancyGrid(grid: OccupancyGrid, initialStructuralHits: Int = config.structuralHitThreshold / 2) {
        require(grid.width == width && grid.height == height) { "Grid dimension mismatch" }
        val bytes = grid.exportInt8()
        for (i in 0 until cellCount) {
            cleanPierceStreak[i] = 0
            when (bytes[i].toInt()) {
                OccupancyGrid.OCCUPIED_BYTE -> {
                    logOdds[i] = (config.occupiedThreshold + 0.8f).coerceIn(config.minLogOdds, config.maxLogOdds)
                    hitCounts[i] = initialStructuralHits.coerceAtLeast(1)
                }
                OccupancyGrid.FREE_BYTE -> {
                    logOdds[i] = (config.freeThreshold - 0.5f).coerceIn(config.minLogOdds, config.maxLogOdds)
                    hitCounts[i] = 0
                }
                else -> {
                    logOdds[i] = 0f
                    hitCounts[i] = 0
                }
            }
        }
        mutationVersion++
    }

    /** Commits a verified healthy map snapshot to the rolling 3-version rollback ring. */
    fun commitVerifiedSnapshot(timestampMs: Long, label: String = "verified"): MapVersionSnapshot {
        val structural = BooleanArray(cellCount) { i ->
            logOdds[i] >= config.occupiedThreshold && hitCounts[i] >= config.structuralHitThreshold
        }
        val snap = MapVersionSnapshot(
            versionId = nextVersionId++,
            timestampMs = timestampMs,
            label = label,
            width = width,
            height = height,
            resolutionM = resolutionM,
            originXM = originXM,
            originYM = originYM,
            cellsInt8 = exportInt8(structuralOnly = false),
            structuralMask = structural,
        )
        while (snapshots.size >= config.maxRollingSnapshots.coerceAtLeast(1)) {
            snapshots.removeFirst()
        }
        snapshots.addLast(snap)
        return snap
    }

    fun snapshotHistory(): List<MapVersionSnapshot> = snapshots.toList()

    /** Rolls back to the newest (or specified) verified snapshot in the rolling ring. */
    fun rollbackToSnapshot(versionId: Long? = null): Boolean {
        val target = if (versionId == null) snapshots.lastOrNull()
        else snapshots.firstOrNull { it.versionId == versionId }
        if (target == null) return false
        for (i in 0 until cellCount) {
            cleanPierceStreak[i] = 0
            when (target.cellsInt8[i].toInt()) {
                OccupancyGrid.OCCUPIED_BYTE -> {
                    logOdds[i] = (config.occupiedThreshold + 0.8f).coerceIn(config.minLogOdds, config.maxLogOdds)
                    hitCounts[i] = if (target.structuralMask[i]) config.structuralHitThreshold else 2
                }
                OccupancyGrid.FREE_BYTE -> {
                    logOdds[i] = (config.freeThreshold - 0.5f).coerceIn(config.minLogOdds, config.maxLogOdds)
                    hitCounts[i] = 0
                }
                else -> {
                    logOdds[i] = 0f
                    hitCounts[i] = 0
                }
            }
        }
        mutationVersion++
        return true
    }

    private fun nextStamp(): Int {
        currentStamp++
        if (currentStamp == Int.MAX_VALUE) {
            stamp.fill(0)
            hitStamp.fill(0)
            currentStamp = 1
        }
        return currentStamp
    }
}