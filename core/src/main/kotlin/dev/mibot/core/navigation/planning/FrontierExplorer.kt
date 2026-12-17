package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Frontier selection parameters.
 *
 * [minClusterCells] drops the 1-3 cell slivers a single sweep leaves behind:
 * a cluster smaller than this is not worth a drive.
 * [passabilityRadiusM] inflates occupied cells and decides at which cells the
 * chassis can stand; 0 disables the check (raw FREE only).
 * [coverageCompleteFraction] is retained for explicit callers but **disabled by
 * default** (1.0 = never reached): it compares against
 * [OccupancyGrid.observedFraction], whose denominator includes the area outside the
 * walls, which is unknown forever. Completion is decided by topology in the
 * coordinator instead — see `ExploreCoordinator.handleNoTarget`.
 */
data class FrontierOptions(
    val minClusterCells: Int = 4,
    val passabilityRadiusM: Double = 0.0,
    val coverageCompleteFraction: Double = 1.0,
    val countMapEdgesAsUnknown: Boolean = true,
) {
    init {
        require(minClusterCells >= 1) { "minClusterCells must be >= 1" }
        require(passabilityRadiusM >= 0.0 && passabilityRadiusM.isFinite())
        require(coverageCompleteFraction in 0.0..1.0)
    }
}

/**
 * One frontier target that already failed, so the explorer stops re-picking it.
 *
 * A single failure is a cooldown: it expires after
 * [FrontierExplorer.BLACKLIST_COOLDOWN_MS] or earlier when the map proves it
 * wrong by growing known-FREE area at least
 * [FrontierExplorer.BLACKLIST_GROWTH_RELEASE] beyond [knownFreeAtFail]. A second
 * failure inside the same neighbourhood makes it permanent for this session.
 *
 * [radiusMm] is measured between cell centres, so the entry covers the whole
 * approach the planner kept failing on rather than one exact cell.
 */
data class FrontierBlacklist(
    val gx: Int,
    val gy: Int,
    val radiusMm: Int,
    val failCount: Int,
    /** Wall-clock ms after which a one-failure entry stops blocking; MAX_VALUE = permanent. */
    val expiresAtMs: Long,
    /** Known-FREE cell count when the failure was recorded; the growth release compares against it. */
    val knownFreeAtFail: Int,
)

/** One connected frontier cluster with its chosen target cell. */
data class FrontierCluster(
    val clusterId: Int,
    val cellCount: Int,
    val targetCell: GridCell,
    val targetWorld: WorldPoint,
    val centroidWorld: WorldPoint,
    val distanceM: Double,
    val score: Double,
    /** The target is standable, reachable in the distance field, and not blacklisted. */
    val reachable: Boolean,
    /**
     * Sparse-fan information gain from the target cell: how many of the probe rays
     * reach unmapped space before hitting a wall or the range limit. A proxy for
     * "how much new area is behind this frontier", not a cell count.
     */
    val informationGain: Int = 0,
)

enum class FrontierReason {
    FOUND,
    COVERAGE_COMPLETE,
    NO_FRONTIER_CELLS,
    ALL_CLUSTERS_EXCLUDED,
    NONE_REACHABLE,
    INVALID_POSE,
}

/** Breakdown of frontier filtering/reachability checks for diagnosis. */
data class FrontierDiagnostics(
    val rawClusters: Int,
    val validClusters: Int,
    val clearancePassed: Int,
    val unreachableSkipped: Int,
    val blacklisted: Int,
) {
    fun compactSummary(): String =
        "raw=$rawClusters,valid=$validClusters,clearancePass=$clearancePassed," +
            "unreachable=$unreachableSkipped,blacklisted=$blacklisted"
}

sealed interface FrontierResult {
    val reason: FrontierReason
    val clusters: List<FrontierCluster>
    val observedFraction: Double
    val diagnostics: FrontierDiagnostics?

    data class Target(
        override val reason: FrontierReason,
        override val clusters: List<FrontierCluster>,
        override val observedFraction: Double,
        val selected: FrontierCluster,
    ) : FrontierResult {
        override var diagnostics: FrontierDiagnostics? = null
            private set

        internal fun withDiagnostics(diag: FrontierDiagnostics): Target = apply { diagnostics = diag }
    }

    data class Complete(
        override val reason: FrontierReason,
        override val clusters: List<FrontierCluster>,
        override val observedFraction: Double,
    ) : FrontierResult {
        override var diagnostics: FrontierDiagnostics? = null
            private set

        internal fun withDiagnostics(diag: FrontierDiagnostics): Complete = apply { diagnostics = diag }
    }
}

/**
 * Frontier-based exploration over the Phase 1 occupancy grid.
 *
 * A frontier cell is a known-FREE cell with at least one UNKNOWN 4-neighbour
 * (cells beyond the map edge count as unknown by default). Clusters are
 * 8-connected groups of frontier cells; a cluster smaller than
 * [FrontierOptions.minClusterCells] is ignored outright.
 *
 * The target of a cluster is its frontier cell nearest the cluster centroid,
 * pulled back up to [TARGET_FALLBACK_RADIUS_CELLS] cells onto a cell the chassis
 * can actually stand at (the centroid cell itself is often wall-hugging and
 * inside the inflation ring).
 *
 * Every cluster is scored by
 * `0.12*min(size,25) - 1.5*d_path - 0.25*|dTheta|/PI`, where `d_path` is the
 * Dijkstra path distance from the robot in the inflation-dilated grid, not the
 * straight-line distance: a frontier just across a wall loses to one further
 * away on the same side. Reachability is that same finite distance field, so
 * there is no separate route hook to reject wall-hugging cells.
 *
 * Nothing here commands motion: it picks a suggested goal, and the global
 * planner decides whether a route exists at all. A target is only retired when
 * the caller reports a real failure via [blacklist].
 */
class FrontierExplorer(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val planner: GlobalPathPlanner = GlobalPathPlanner(),
) {

    private val entries = ArrayList<FrontierBlacklist>()

    /** Known-FREE cell count of the last explored grid; the baseline for the growth release. */
    private var lastKnownFreeCells = 0

    /** Resolution of the last explored grid, so [blacklist] can turn a cell radius into metres. */
    private var lastResolutionM = DEFAULT_RESOLUTION_M

    /** Active blacklist entries; one-failure entries are pruned once they expire. */
    val blacklistEntries: List<FrontierBlacklist> get() = entries.toList()

    /**
     * Records that driving to [cell] failed. A second failure within
     * [BLACKLIST_RADIUS_MM] of the same neighbourhood makes the entry permanent
     * for this session; the first is a cooldown that known-FREE growth can
     * release early.
     */
    fun blacklist(cell: GridCell, atMs: Long = clockMs()) {
        val resolution = lastResolutionM.takeIf { it > 0.0 && it.isFinite() } ?: DEFAULT_RESOLUTION_M
        val radiusM = BLACKLIST_RADIUS_MM / 1000.0
        val index = entries.indexOfFirst { entry ->
            val dx = (cell.x - entry.gx) * resolution
            val dy = (cell.y - entry.gy) * resolution
            dx * dx + dy * dy <= radiusM * radiusM
        }
        if (index >= 0) {
            val previous = entries[index]
            val failCount = previous.failCount + 1
            entries[index] = previous.copy(
                gx = cell.x,
                gy = cell.y,
                failCount = failCount,
                expiresAtMs = if (failCount >= PERMANENT_FAIL_COUNT) Long.MAX_VALUE
                else atMs + BLACKLIST_COOLDOWN_MS,
                knownFreeAtFail = lastKnownFreeCells,
            )
        } else {
            entries.add(
                FrontierBlacklist(
                    gx = cell.x,
                    gy = cell.y,
                    radiusMm = BLACKLIST_RADIUS_MM,
                    failCount = 1,
                    expiresAtMs = atMs + BLACKLIST_COOLDOWN_MS,
                    knownFreeAtFail = lastKnownFreeCells,
                ),
            )
        }
    }

    fun clearBlacklist() = entries.clear()

    fun explore(
        grid: OccupancyGrid,
        robotPose: Pose2D,
        options: FrontierOptions = FrontierOptions(),
    ): FrontierResult {
        if (!robotPose.isFinite) {
            return FrontierResult.Complete(FrontierReason.INVALID_POSE, emptyList(), grid.observedFraction())
        }
        val nowMs = clockMs()
        val observedFraction = grid.observedFraction()
        if (observedFraction >= options.coverageCompleteFraction) {
            return FrontierResult.Complete(FrontierReason.COVERAGE_COMPLETE, emptyList(), observedFraction)
        }

        val width = grid.width
        val height = grid.height
        val frontierMask = BooleanArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (grid.stateAt(x, y) != GridCellState.FREE) continue
                if (hasUnknownNeighbour(grid, x, y, options.countMapEdgesAsUnknown)) {
                    frontierMask[y * width + x] = true
                }
            }
        }

        val frontierIndexes = frontierMask.indices.filter { frontierMask[it] }
        if (frontierIndexes.isEmpty()) {
            return FrontierResult.Complete(FrontierReason.NO_FRONTIER_CELLS, emptyList(), observedFraction)
        }

        val robotCell = grid.worldToCell(robotPose.xM, robotPose.yM)
            ?: return FrontierResult.Complete(FrontierReason.INVALID_POSE, emptyList(), observedFraction)
        val costmap = PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = options.passabilityRadiusM,
            overlay = emptyList(),
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
        )
        val robotIdx = robotCell.y * width + robotCell.x
        val seedCell = if (costmap.inflated[robotIdx] && !costmap.lethal[robotIdx]) {
            findNearestPassableEscapeCell(grid, costmap, robotCell, options.passabilityRadiusM) ?: robotCell
        } else {
            robotCell
        }
        val distanceField = planner.computeDistanceField(costmap, seedCell)

        val knownFree = countKnownFree(grid)
        lastKnownFreeCells = knownFree
        lastResolutionM = grid.resolutionM
        pruneBlacklist(knownFree, nowMs)

        val clusters = ArrayList<FrontierCluster>()
        val visitedMask = BooleanArray(width * height)
        var clusterId = 0
        var unreachableSkipped = 0
        var blacklisted = 0
        for (seed in frontierIndexes) {
            if (visitedMask[seed]) continue
            val members = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.addLast(seed)
            visitedMask[seed] = true
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                members.add(current)
                val cx = current % width
                val cy = current / width
                for (move in NEIGHBOURS_8) {
                    val nx = cx + move.first
                    val ny = cy + move.second
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (!frontierMask[next] || visitedMask[next]) continue
                    visitedMask[next] = true
                    queue.addLast(next)
                }
            }
            if (members.size < options.minClusterCells) {
                clusterId++
                continue
            }
            val assessment = buildCluster(
                grid = grid,
                costmap = costmap,
                distanceField = distanceField,
                clusterId = clusterId,
                members = members,
                robotPose = robotPose,
                nowMs = nowMs,
            )
            clusters.add(assessment.cluster)
            when (assessment.rejection) {
                ClusterRejection.UNREACHABLE -> unreachableSkipped++
                ClusterRejection.BLACKLISTED -> blacklisted++
                ClusterRejection.NO_STANDING_CELL,
                ClusterRejection.NONE -> Unit
            }
            clusterId++
        }

        val sorted = clusters.sortedWith(
            compareByDescending<FrontierCluster> { it.score }
                .thenBy { it.distanceM }
                .thenBy { it.clusterId },
        )
        val diag = FrontierDiagnostics(
            rawClusters = clusterId,
            validClusters = sorted.size,
            clearancePassed = sorted.count { it.reachable },
            unreachableSkipped = unreachableSkipped,
            blacklisted = blacklisted,
        )
        if (sorted.isEmpty()) {
            return FrontierResult.Complete(FrontierReason.ALL_CLUSTERS_EXCLUDED, emptyList(), observedFraction)
                .withDiagnostics(diag)
        }
        val chosen = sorted.firstOrNull { it.reachable }
            ?: return FrontierResult.Complete(FrontierReason.NONE_REACHABLE, sorted, observedFraction)
                .withDiagnostics(diag)
        return FrontierResult.Target(FrontierReason.FOUND, sorted, observedFraction, chosen)
            .withDiagnostics(diag)
    }

    private fun hasUnknownNeighbour(
        grid: OccupancyGrid,
        x: Int,
        y: Int,
        countMapEdgesAsUnknown: Boolean,
    ): Boolean {
        for (move in NEIGHBOURS_4) {
            val nx = x + move.first
            val ny = y + move.second
            if (nx !in 0 until grid.width || ny !in 0 until grid.height) {
                if (countMapEdgesAsUnknown) return true
                continue
            }
            if (grid.stateAt(nx, ny) == GridCellState.UNKNOWN) return true
        }
        return false
    }

    private enum class ClusterRejection { NONE, NO_STANDING_CELL, UNREACHABLE, BLACKLISTED }

    private data class ClusterAssessment(
        val cluster: FrontierCluster,
        val rejection: ClusterRejection,
    )

    private fun buildCluster(
        grid: OccupancyGrid,
        costmap: PlanCostmap,
        distanceField: FloatArray,
        clusterId: Int,
        members: List<Int>,
        robotPose: Pose2D,
        nowMs: Long,
    ): ClusterAssessment {
        var sumX = 0.0
        var sumY = 0.0
        for (index in members) {
            val (wx, wy) = grid.cellCenterWorld(index % grid.width, index / grid.width)
            sumX += wx
            sumY += wy
        }
        val centroid = WorldPoint(sumX / members.size, sumY / members.size)
        val p0 = nearestMemberToCentroid(grid, members, centroid)
        val target = chooseTarget(costmap, p0)

        if (target == null) {
            val (px, py) = grid.cellCenterWorld(p0 % grid.width, p0 / grid.width)
            val point = WorldPoint(px, py)
            return ClusterAssessment(
                FrontierCluster(
                    clusterId = clusterId,
                    cellCount = members.size,
                    targetCell = GridCell(p0 % grid.width, p0 / grid.width),
                    targetWorld = point,
                    centroidWorld = centroid,
                    distanceM = planarDistance(robotPose, point),
                    score = Double.NEGATIVE_INFINITY,
                    reachable = false,
                ),
                ClusterRejection.NO_STANDING_CELL,
            )
        }

        val targetCell = GridCell(target % grid.width, target / grid.width)
        val (tx, ty) = grid.cellCenterWorld(targetCell.x, targetCell.y)
        val point = WorldPoint(tx, ty)
        val pathDistanceM = distanceField[target]
        val headingDeltaRad = abs(
            PoseMath.angleDelta(robotPose.yawRad, atan2(ty - robotPose.yM, tx - robotPose.xM)),
        )
        val gain = informationGain(grid, targetCell.x, targetCell.y)
        val score = SCORE_GAIN_WEIGHT * gain +
            SCORE_SIZE_WEIGHT * min(members.size, SCORE_SIZE_CAP) -
            SCORE_PATH_WEIGHT * pathDistanceM -
            SCORE_HEADING_WEIGHT * headingDeltaRad / PI

        val rejection = when {
            !pathDistanceM.isFinite() -> ClusterRejection.UNREACHABLE
            isBlacklisted(targetCell, grid.resolutionM, nowMs) -> ClusterRejection.BLACKLISTED
            else -> ClusterRejection.NONE
        }
        return ClusterAssessment(
            FrontierCluster(
                clusterId = clusterId,
                cellCount = members.size,
                targetCell = targetCell,
                targetWorld = point,
                centroidWorld = centroid,
                distanceM = planarDistance(robotPose, point),
                score = if (rejection == ClusterRejection.NONE) score else Double.NEGATIVE_INFINITY,
                reachable = rejection == ClusterRejection.NONE,
                informationGain = gain,
            ),
            rejection,
        )
    }

    internal fun informationGain(grid: OccupancyGrid, cellX: Int, cellY: Int): Int {
        val stepM = grid.resolutionM
        if (stepM <= 0.0) return 0
        val maxSteps = (INFORMATION_GAIN_RANGE_M / stepM).toInt()
        if (maxSteps <= 0) return 0
        val (ox, oy) = grid.cellCenterWorld(cellX, cellY)
        var open = 0
        for (ray in 0 until INFORMATION_GAIN_RAYS) {
            val bearing = 2.0 * PI * ray / INFORMATION_GAIN_RAYS
            val dx = kotlin.math.cos(bearing) * stepM
            val dy = kotlin.math.sin(bearing) * stepM
            for (step in 1..maxSteps) {
                val cell = grid.worldToCell(ox + dx * step, oy + dy * step) ?: break
                when (grid.stateAt(cell.x, cell.y)) {
                    GridCellState.UNKNOWN -> {
                        open++
                        break
                    }
                    GridCellState.OCCUPIED -> break
                    GridCellState.FREE -> Unit
                }
            }
        }
        return open
    }

    private fun nearestMemberToCentroid(
        grid: OccupancyGrid,
        members: List<Int>,
        centroid: WorldPoint,
    ): Int {
        var best = members.first()
        var bestDistanceSq = Double.MAX_VALUE
        for (index in members) {
            val (wx, wy) = grid.cellCenterWorld(index % grid.width, index / grid.width)
            val dx = wx - centroid.xM
            val dy = wy - centroid.yM
            val distanceSq = dx * dx + dy * dy
            if (distanceSq < bestDistanceSq) {
                bestDistanceSq = distanceSq
                best = index
            }
        }
        return best
    }

    private fun chooseTarget(
        costmap: PlanCostmap,
        p0: Int,
    ): Int? {
        if (isStandable(costmap, p0)) return p0
        val width = costmap.width
        val height = costmap.height
        val distances = IntArray(width * height) { -1 }
        val queue = ArrayDeque<Int>()
        distances[p0] = 0
        queue.addLast(p0)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val steps = distances[current]
            if (steps > 0 && isStandable(costmap, current)) return current
            if (steps >= TARGET_FALLBACK_RADIUS_CELLS) continue
            val cx = current % width
            val cy = current / width
            for (move in NEIGHBOURS_8) {
                val nx = cx + move.first
                val ny = cy + move.second
                if (nx !in 0 until width || ny !in 0 until height) continue
                val next = ny * width + nx
                if (distances[next] != -1) continue
                distances[next] = steps + 1
                queue.addLast(next)
            }
        }
        return null
    }

    private fun isStandable(costmap: PlanCostmap, index: Int): Boolean =
        costmap.isFreeCell(unknownTraversable = false, index)

    private fun isBlacklisted(cell: GridCell, resolutionM: Double, nowMs: Long): Boolean {
        if (entries.isEmpty()) return false
        for (entry in entries) {
            if (entry.expiresAtMs != Long.MAX_VALUE && nowMs >= entry.expiresAtMs) continue
            val dx = (cell.x - entry.gx) * resolutionM
            val dy = (cell.y - entry.gy) * resolutionM
            val radiusM = entry.radiusMm / 1000.0
            if (dx * dx + dy * dy <= radiusM * radiusM) return true
        }
        return false
    }

    private fun pruneBlacklist(knownFree: Int, nowMs: Long) {
        if (entries.isEmpty()) return
        entries.removeAll { entry ->
            if (entry.failCount >= PERMANENT_FAIL_COUNT) return@removeAll false
            if (nowMs >= entry.expiresAtMs) return@removeAll true
            val needed = max(1, ceil(entry.knownFreeAtFail * BLACKLIST_GROWTH_RELEASE).toInt())
            knownFree - entry.knownFreeAtFail >= needed
        }
    }

    private fun countKnownFree(grid: OccupancyGrid): Int {
        var known = 0
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                if (grid.stateAt(x, y) == GridCellState.FREE) known++
            }
        }
        return known
    }

    /**
     * When the robot starts parked next to a wall or dock (inside the inflation halo,
     * but not in a lethal occupied cell), BFS through raw non-occupied cells within the
     * inflation radius to find the nearest clear standable cell to seed the distance field.
     */
    private fun findNearestPassableEscapeCell(
        grid: OccupancyGrid,
        costmap: PlanCostmap,
        start: GridCell,
        passabilityRadiusM: Double,
    ): GridCell? {
        val maxSteps = if (grid.resolutionM > 0.0) {
            ceil(passabilityRadiusM / grid.resolutionM).toInt().coerceIn(1, 6) + 1
        } else {
            2
        }
        val width = grid.width
        val height = grid.height
        val visited = BooleanArray(width * height)
        val queue = ArrayDeque<Pair<GridCell, Int>>()
        visited[start.y * width + start.x] = true
        queue.addLast(start to 0)
        while (queue.isNotEmpty()) {
            val (cur, dist) = queue.removeFirst()
            val idx = cur.y * width + cur.x
            if (dist > 0 && costmap.isFreeCell(unknownTraversable = false, index = idx)) {
                return cur
            }
            if (dist >= maxSteps) continue
            for (move in NEIGHBOURS_8) {
                val nx = cur.x + move.first
                val ny = cur.y + move.second
                if (nx !in 0 until width || ny !in 0 until height) continue
                val nIdx = ny * width + nx
                if (visited[nIdx] || costmap.lethal[nIdx]) continue
                visited[nIdx] = true
                queue.addLast(GridCell(nx, ny) to (dist + 1))
            }
        }
        return null
    }

    private fun planarDistance(pose: Pose2D, point: WorldPoint): Double {
        val dx = point.xM - pose.xM
        val dy = point.yM - pose.yM
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    companion object {
        const val BLACKLIST_COOLDOWN_MS: Long = 60_000L
        const val BLACKLIST_RADIUS_MM: Int = 450
        const val BLACKLIST_GROWTH_RELEASE: Double = 0.05
        const val PERMANENT_FAIL_COUNT: Int = 2
        const val TARGET_FALLBACK_RADIUS_CELLS: Int = 3

        internal const val SCORE_SIZE_WEIGHT = 0.12
        internal const val SCORE_SIZE_CAP = 25
        internal const val SCORE_PATH_WEIGHT = 1.5
        internal const val SCORE_HEADING_WEIGHT = 0.25
        internal const val SCORE_GAIN_WEIGHT = 0.30
        internal const val INFORMATION_GAIN_RAYS = 45
        internal const val INFORMATION_GAIN_RANGE_M = 3.5

        private const val DEFAULT_RESOLUTION_M = 0.1
        private val NEIGHBOURS_4 = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        private val NEIGHBOURS_8 = listOf(
            1 to 0, -1 to 0, 0 to 1, 0 to -1,
            1 to 1, 1 to -1, -1 to 1, -1 to -1,
        )
    }
}
