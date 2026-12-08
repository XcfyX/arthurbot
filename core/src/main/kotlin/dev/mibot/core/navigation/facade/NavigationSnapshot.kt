package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.MapHeader
import dev.mibot.core.navigation.mapping.MapUpdateStats
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.SweepDropReason
import dev.mibot.core.navigation.planning.BlockageReport
import dev.mibot.core.navigation.planning.FrontierCluster
import dev.mibot.core.navigation.planning.FrontierReason
import dev.mibot.core.navigation.planning.PlanErrorCode
import dev.mibot.core.navigation.planning.PlannedWaypoint
import dev.mibot.core.navigation.planning.RecoveryStatus
import dev.mibot.core.navigation.planning.WorldPoint

/**
 * Coarse navigation phase exposed to the UI. It is derived from the recovery
 * state machine and the presence of a planned path; it is never a motion
 * permit (STOP / watchdog / ARM / leases stay outside this facade).
 */
enum class NavigationStatus { IDLE, MAPPING, NAVIGATING, BLOCKED, REPLANNING, STUCK }

/** Why a whole frame was refused before it could reach the occupancy grid. */
enum class FrameRejectReason {
    /** The JSON document could not be parsed (mapper's MALFORMED_INPUT). */
    MALFORMED_INPUT,
    /** Arrived inside [NavigationConfig.minFrameIntervalMs] of the previous processed frame. */
    THROTTLED,
}

/** Outcome of feeding one lidar frame into the facade. */
data class SweepIngestResult(
    val accepted: Boolean,
    val dropReason: SweepDropReason?,
    val rejectReason: FrameRejectReason?,
    val restartedEpoch: Boolean,
    val pose: Pose2D?,
    val stats: MapUpdateStats?,
)

/** Facade counters; monotonic for the lifetime of the controller. */
data class FrameCounters(
    val odometryAccepted: Long = 0,
    val odometryRejected: Long = 0,
    val sweepsAccepted: Long = 0,
    val sweepsDropped: Long = 0,
    val framesThrottled: Long = 0,
    val framesMalformed: Long = 0,
)

/** Why map save/load failed. Planning failures use [PlanErrorCode] instead. */
enum class MapPersistenceError {
    NOT_FOUND,
    IO_ERROR,
    INVALID_FILE,
    VERSION_MISMATCH,
    GEOMETRY_MISMATCH,
    /** A save/load without any usable pose. */
    NO_POSE,
    /** The file belongs to a different firmware boot/origin epoch than the live stream. */
    EPOCH_MISMATCH,
}

sealed interface MapSaveResult {
    data class Saved(
        val header: MapHeader,
        val path: String,
        val byteCount: Int,
    ) : MapSaveResult

    data class Failed(
        val code: MapPersistenceError,
        val detail: String,
    ) : MapSaveResult
}

sealed interface MapLoadResult {
    data class Loaded(
        val header: MapHeader,
        val width: Int,
        val height: Int,
        val resolutionM: Double,
        val pose: Pose2D,
    ) : MapLoadResult

    data class Failed(
        val code: MapPersistenceError,
        val detail: String,
    ) : MapLoadResult
}

/** The last planning failure, kept so a UI never has to show an empty path without a reason. */
data class PlanFailure(
    val code: PlanErrorCode,
    val detail: String,
    val atMs: Long,
)

/** Anything the facade itself refused, with a concrete code. */
data class NavigationError(
    val code: MapPersistenceError,
    val detail: String,
    val atMs: Long,
)

/**
 * Immutable copy of the occupancy grid. [cells] is row-major int8
 * (`-1 unknown / 0 free / 100 occupied`) exactly as MBT-MAP/1 stores it; the
 * array is copied on entry and again on every [copyCells] call, so a snapshot
 * can be handed to a UI thread without aliasing the live mapper.
 *
 * Equality compares map content only (geometry, observed fraction and cells).
 * [revision] is the controller revision this view was taken at; it is view
 * metadata, not map content, so two snapshots of the same map taken at
 * different times (or by a fresh controller after a load) are equal.
 */
class GridSnapshot(
    val width: Int,
    val height: Int,
    val resolutionM: Double,
    val originXM: Double,
    val originYM: Double,
    val observedFraction: Double,
    val revision: Long,
    private val cells: ByteArray,
) {
    val cellCount: Int get() = width * height

    fun inBounds(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    /** Encoded value for a cell; out-of-bounds reads as unknown. */
    fun encodedValueAt(x: Int, y: Int): Int =
        if (!inBounds(x, y)) OccupancyGrid.UNKNOWN_BYTE else cells[y * width + x].toInt()

    fun stateAt(x: Int, y: Int): GridCellState = when (encodedValueAt(x, y)) {
        OccupancyGrid.OCCUPIED_BYTE -> GridCellState.OCCUPIED
        OccupancyGrid.FREE_BYTE -> GridCellState.FREE
        else -> GridCellState.UNKNOWN
    }

    fun copyCells(): ByteArray = cells.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GridSnapshot) return false
        return width == other.width && height == other.height &&
            resolutionM == other.resolutionM && originXM == other.originXM &&
            originYM == other.originYM && observedFraction == other.observedFraction &&
            cells.contentEquals(other.cells)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + resolutionM.hashCode()
        result = 31 * result + originXM.hashCode()
        result = 31 * result + originYM.hashCode()
        result = 31 * result + observedFraction.hashCode()
        result = 31 * result + cells.contentHashCode()
        return result
    }

    override fun toString(): String =
        "GridSnapshot(${width}x$height@${resolutionM}m origin=($originXM,$originYM) " +
            "observed=${"%.3f".format(java.util.Locale.ROOT, observedFraction)} revision=$revision)"
}

/**
 * One read-only view of the whole navigation stack. Every field is an
 * immutable copy; UI and other consumers may hold it indefinitely.
 */
data class NavigationSnapshot(
    val revision: Long,
    val status: NavigationStatus,
    val pose: Pose2D?,
    val poseAtMs: Long?,
    val grid: GridSnapshot,
    val currentPath: List<PlannedWaypoint>?,
    val currentGoal: WorldPoint?,
    val lastPlanFailure: PlanFailure?,
    val frontierTarget: FrontierCluster?,
    val frontierReason: FrontierReason?,
    val blockage: BlockageReport?,
    val recovery: RecoveryStatus,
    val lastError: NavigationError?,
    val mapId: String?,
    val homeRecorded: Boolean,
    val frames: FrameCounters,
    val fusedDistanceM: Double = 0.0,
    val fusedLinearMps: Double = 0.0,
    val fusedAngularRadPs: Double = 0.0,
    val fusedTrail: List<Pose2D> = emptyList(),
    val relocalized: Boolean = false,
)
