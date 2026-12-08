package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The map pane's three display states. Polling freshness and map retention are separate. */
internal enum class MapDisplayState { LIVE, STALE, ENDED }

internal const val LIVE_MAP_WIDTH = 80
internal const val LIVE_MAP_HEIGHT = 80
internal const val LIVE_MAP_RESOLUTION_M = 0.1
internal const val LIVE_MAP_CELL_COUNT = LIVE_MAP_WIDTH * LIVE_MAP_HEIGHT

/**
 * The single UI map copy of an exploration round.
 *
 * [cells] is always the fixed 80×80 / 0.1 m MBT-MAP/1 int8 body
 * (`-1 unknown / 0 free / 100 occupied`). A successful map poll merges the
 * device's `LIDAR-MAP/1` frame into this copy and sets [MapDisplayState.LIVE];
 * `MAP_UNAVAILABLE` or a single failed/timeout frame only switches it to
 * [MapDisplayState.STALE] and never blanks the canvas. A device origin change
 * (`originId`/`boot`, or `originEpoch` once the firmware reports it) freezes
 * the current copy until the first valid frame of the new generation arrives.
 *
 * The first frame of a new generation is allowed to replace the copy because
 * it describes a different ODOM frame; the old canvas is not blanked merely
 * because a poll failed.
 */
internal data class LiveMapState(
    val sessionId: Long = 0L,
    val originPose: Pose2D? = null,
    val width: Int = LIVE_MAP_WIDTH,
    val height: Int = LIVE_MAP_HEIGHT,
    val resolutionM: Double = LIVE_MAP_RESOLUTION_M,
    val cells: ByteArray = ByteArray(LIVE_MAP_CELL_COUNT) { OccupancyGrid.UNKNOWN_BYTE.toByte() },
    val lastRobotPose: Pose2D? = null,
    val lastAcceptedSweeps: Long? = null,
    val lastValidAtMs: Long? = null,
    val displayState: MapDisplayState = MapDisplayState.STALE,
    val boot: Long? = null,
    val originId: Long? = null,
    /** Firmware `originEpoch` from LIDAR-MAP/1 (WP-D2). On the current base it tracks `originId`. */
    val originEpoch: Long? = null,
) {
    val cellCount: Int get() = width * height

    /** Count of cells the map knows to be free; the autosave/transfer threshold input. */
    val knownFreeCells: Int get() = cells.count { it.toInt() == OccupancyGrid.FREE_BYTE }
}

/**
 * Merges revision-gated `LIDAR-MAP/1` snapshots into one retained copy.
 *
 * All mutations are serialized; [state] is the pane's sole map data source.
 * It never requests control, never sends motion and never writes the device.
 */
internal class LiveMapReplica(
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val mutable = MutableStateFlow(LiveMapState())
    val state: StateFlow<LiveMapState> = mutable.asStateFlow()

    private var sessionId = 0L
    private var originPose: Pose2D? = null
    private var originId: Long? = null
    private var originEpoch: Long? = null
    private var boot: Long? = null
    private var cells = ByteArray(LIVE_MAP_CELL_COUNT) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
    private var lastRobotPose: Pose2D? = null
    private var lastAcceptedSweeps: Long? = null
    private var lastValidAtMs: Long? = null
    private var displayState = MapDisplayState.STALE

    // A first frame of the new ODOM generation is adopted; until it arrives the old copy stays.
    private var pendingOriginId: Long? = null
    private var pendingBoot: Long? = null
    private var pendingOriginEpoch: Long? = null
    private var pendingOriginPose: Pose2D? = null

    /** Start a fresh exploration session; the canvas is cleared because this is a new round. */
    fun beginSession(newSessionId: Long): LiveMapState = synchronized(lock) {
        sessionId = newSessionId
        originPose = null
        originId = null
        originEpoch = null
        boot = null
        cells = ByteArray(LIVE_MAP_CELL_COUNT) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
        lastRobotPose = null
        lastAcceptedSweeps = null
        lastValidAtMs = null
        displayState = MapDisplayState.STALE
        clearPendingOrigin()
        publish()
    }

    /**
     * One poll result. `Frame` merges and goes LIVE; `Unchanged` stays LIVE without
     * touching cells; `Unavailable`/`Failed` only go STALE.
     */
    fun onResult(
        result: LidarMapResult,
        robotPose: OdomPose? = null,
        acceptedSweeps: Long? = null,
        atMs: Long = now(),
    ): LiveMapState = when (result) {
        is LidarMapResult.Frame -> onFrame(result.map, robotPose, acceptedSweeps, atMs)
        is LidarMapResult.Unchanged -> onPollAlive(atMs)
        is LidarMapResult.Unavailable -> onMapUnavailable(atMs)
        is LidarMapResult.Failed -> onMapUnavailable(atMs)
    }

    fun onFrame(
        frame: LidarMapFrame,
        robotPose: OdomPose? = null,
        acceptedSweeps: Long? = null,
        atMs: Long = now(),
    ): LiveMapState = synchronized(lock) {
        if (!supportedGeometry(frame)) {
            // A different geometry cannot be merged into the fixed 80×80 copy: retain, mark stale.
            if (displayState != MapDisplayState.ENDED) displayState = MapDisplayState.STALE
            publish()
            return@synchronized mutable.value
        }
        val frameEpoch = frame.originEpochOrNull()
        if (originId != null || boot != null || originEpoch != null) {
            if (originChanged(frame, frameEpoch)) {
                when {
                    pendingOriginId != null || pendingBoot != null || pendingOriginEpoch != null -> {
                        if (!matchesPending(frame, frameEpoch)) {
                            // Still the old generation or an unconfirmed one: keep frozen.
                            if (displayState != MapDisplayState.ENDED) displayState = MapDisplayState.STALE
                            publish()
                            return@synchronized mutable.value
                        }
                        adoptPendingOrigin()
                    }
                    else -> {
                        // Freeze the visible copy now; do not clear it for a poll-level change.
                        rememberPendingOrigin(frame, frameEpoch)
                        if (displayState != MapDisplayState.ENDED) displayState = MapDisplayState.STALE
                        publish()
                        return@synchronized mutable.value
                    }
                }
            }
        } else {
            originPose = gridOriginOf(frame)
        }
        if (originPose == null) originPose = gridOriginOf(frame)
        originId = frame.originId
        originEpoch = frameEpoch
        boot = frame.boot
        mergeCells(frame)
        robotPose?.let { lastRobotPose = poseInMapFrame(frame, it) }
        if (acceptedSweeps != null) lastAcceptedSweeps = acceptedSweeps
        lastValidAtMs = atMs
        displayState = MapDisplayState.LIVE
        publish()
        mutable.value
    }

    /** `MAP_UNAVAILABLE` or a single-frame poll failure: stale, retain every cell. */
    fun onMapUnavailable(atMs: Long = now()): LiveMapState = synchronized(lock) {
        if (displayState != MapDisplayState.ENDED) displayState = MapDisplayState.STALE
        publish()
    }

    /** A successful `unchanged` poll: freshness is LIVE, cells are untouched. */
    fun onPollAlive(atMs: Long = now()): LiveMapState = synchronized(lock) {
        if (displayState != MapDisplayState.ENDED && !originChangePending) {
            displayState = MapDisplayState.LIVE
        }
        publish()
    }

    /** Polling paused (left the page / link dropped): retain the copy, mark it stale. */
    fun onPollingPaused(atMs: Long = now()): LiveMapState = synchronized(lock) {
        if (displayState != MapDisplayState.ENDED) displayState = MapDisplayState.STALE
        publish()
    }

    /** Terminal archive has been written; keep showing it even if later polls fail. */
    fun markEnded(): LiveMapState = synchronized(lock) {
        displayState = MapDisplayState.ENDED
        publish()
    }

    private fun supportedGeometry(frame: LidarMapFrame): Boolean =
        frame.width == LIVE_MAP_WIDTH && frame.height == LIVE_MAP_HEIGHT &&
            frame.resolutionMm.isFinite() &&
            kotlin.math.abs(frame.resolutionMm - LIVE_MAP_RESOLUTION_M * 1000.0) < 1e-6

    private fun LidarMapFrame.originEpochOrNull(): Long? = originId

    private fun originChanged(frame: LidarMapFrame, frameEpoch: Long?): Boolean {
        if (originId != null && frame.originId != null && frame.originId != originId) return true
        val currentBoot = boot
        if (currentBoot != null && currentBoot > 0L && frame.boot > 0L &&
            frame.boot != currentBoot
        ) {
            return true
        }
        if (originEpoch != null && frameEpoch != null && frameEpoch != originEpoch) return true
        return false
    }

    private val originChangePending: Boolean
        get() = pendingOriginId != null || pendingBoot != null || pendingOriginEpoch != null

    private fun rememberPendingOrigin(frame: LidarMapFrame, frameEpoch: Long?) {
        pendingOriginId = frame.originId
        pendingBoot = frame.boot
        pendingOriginEpoch = frameEpoch
        pendingOriginPose = gridOriginOf(frame)
    }

    private fun matchesPending(frame: LidarMapFrame, frameEpoch: Long?): Boolean =
        frame.originId == pendingOriginId && frame.boot == pendingBoot &&
            frameEpoch == pendingOriginEpoch

    /** The first valid frame of the announced generation replaces the copy and resumes LIVE. */
    private fun adoptPendingOrigin() {
        cells = ByteArray(LIVE_MAP_CELL_COUNT) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
        originPose = pendingOriginPose
        originId = pendingOriginId
        originEpoch = pendingOriginEpoch
        boot = pendingBoot
        lastRobotPose = null
        lastValidAtMs = null
        clearPendingOrigin()
    }

    private fun clearPendingOrigin() {
        pendingOriginId = null
        pendingBoot = null
        pendingOriginEpoch = null
        pendingOriginPose = null
    }

    private fun gridOriginOf(frame: LidarMapFrame): Pose2D =
        Pose2D(
            xM = -frame.halfExtentXMm / 1000.0,
            yM = -frame.halfExtentYMm / 1000.0,
            yawRad = Math.toRadians(frame.frameRotationDeg),
        )

    private fun poseInMapFrame(frame: LidarMapFrame, pose: OdomPose): Pose2D {
        val (x, y) = frame.mapFramePoint(pose.xMm, pose.yMm)
        return Pose2D(
            xM = x / 1000.0,
            yM = y / 1000.0,
            yawRad = Math.toRadians(frame.headingInMapDeg(pose.headingDeg)),
        )
    }

    private fun mergeCells(frame: LidarMapFrame) {
        val out = ByteArray(LIVE_MAP_CELL_COUNT)
        for (i in out.indices) {
            out[i] = when (frame.cells[i]) {
                '1' -> OccupancyGrid.FREE_BYTE.toByte()
                '2' -> OccupancyGrid.OCCUPIED_BYTE.toByte()
                else -> OccupancyGrid.UNKNOWN_BYTE.toByte()
            }
        }
        cells = out
    }

    private fun publish(): LiveMapState {
        val next = LiveMapState(
            sessionId = sessionId,
            originPose = originPose,
            cells = cells.copyOf(),
            lastRobotPose = lastRobotPose,
            lastAcceptedSweeps = lastAcceptedSweeps,
            lastValidAtMs = lastValidAtMs,
            displayState = displayState,
            boot = boot,
            originId = originId,
            originEpoch = originEpoch,
        )
        mutable.value = next
        return next
    }
}
