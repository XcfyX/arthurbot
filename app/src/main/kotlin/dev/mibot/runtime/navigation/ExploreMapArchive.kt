package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.MapFileCodec
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Session autosave and terminal transfer for the exploration map copy.
 *
 * Two rules from the exploration redesign (WP-D1):
 * 1. while a round is RUNNING, overwrite the session draft at most once per
 *    [DRAFT_INTERVAL_MS] and only when [LiveMapState.knownFreeCells] grew by at
 *    least [DRAFT_MIN_NEW_FREE_CELLS] since the last draft;
 * 2. on any terminal phase with at least [MAP_MIN_KNOWN_FREE_CELLS], write the
 *    named map `explore_yyyyMMdd_HHmm_<terminal>.mbtmap` through
 *    [MapFileCodec] (MBT-MAP/1, 80×80, 0.1 m, int8) and switch the copy to
 *    [MapDisplayState.ENDED].
 *
 * Files are written by [MapFileCodec.save], which is the existing atomic temp →
 * verify → rename path; this class never invents a second map format.
 */
internal class ExploreMapArchive(
    private val dir: File,
    private val replica: LiveMapReplica,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val clock: () -> Instant = { Instant.now() },
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val lock = Any()
    private val nameFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmm", Locale.ROOT).withZone(zone)

    private var phase = ExplorePhase.IDLE
    private var draftingSession = Long.MIN_VALUE
    private var lastDraftAtMs = Long.MIN_VALUE
    private var lastDraftFreeCells = 0
    private var terminalSession = Long.MIN_VALUE
    private var lastArchivedPath: String? = null
    private var lastError: String? = null

    /** Latest written map (draft or named), for diagnostics/tests. */
    fun lastWrittenPath(): String? = synchronized(lock) { lastArchivedPath }

    /** Latest write error; a failed transfer must not be reported as a successful archive. */
    fun lastWriteError(): String? = synchronized(lock) { lastError }

    /** Feed every exploration phase change; terminal phases trigger the named transfer. */
    fun onExploreStatus(status: ExploreStatus, atMs: Long = now()): Unit = synchronized(lock) {
        phase = status.phase
        if (phase !in TERMINAL_PHASES) return@synchronized
        val snapshot = replica.state.value
        if (snapshot.sessionId == terminalSession) return@synchronized
        terminalSession = snapshot.sessionId
        if (snapshot.knownFreeCells < MAP_MIN_KNOWN_FREE_CELLS) return@synchronized
        val token = terminalToken(phase, status.reason)
        val path = File(dir, "explore_${nameFormat.format(clock())}_$token.mbtmap")
        runCatching { writeMap(path, snapshot) }
            .onSuccess {
                lastArchivedPath = path.absolutePath
                lastError = null
                replica.markEnded()
            }
            .onFailure { e ->
                lastError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
            }
    }

    /** Feed every replica copy update; RUNNING updates may overwrite the session draft. */
    fun onReplica(state: LiveMapState, atMs: Long = now()): Unit = synchronized(lock) {
        if (phase != ExplorePhase.RUNNING) return@synchronized
        if (state.displayState != MapDisplayState.LIVE) return@synchronized
        if (state.sessionId != draftingSession) {
            draftingSession = state.sessionId
            lastDraftAtMs = atMs
            lastDraftFreeCells = state.knownFreeCells
            return@synchronized
        }
        if (atMs - lastDraftAtMs < DRAFT_INTERVAL_MS) return@synchronized
        if (state.knownFreeCells - lastDraftFreeCells < DRAFT_MIN_NEW_FREE_CELLS) return@synchronized
        val path = File(dir, "explore_draft_${state.sessionId}.mbtmap")
        runCatching { writeMap(path, state) }
            .onSuccess {
                lastDraftAtMs = atMs
                lastDraftFreeCells = state.knownFreeCells
                lastArchivedPath = path.absolutePath
                lastError = null
            }
            .onFailure { e ->
                lastError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
            }
    }

    private fun writeMap(path: File, state: LiveMapState) {
        val grid = OccupancyGrid(
            width = state.width,
            height = state.height,
            resolutionM = state.resolutionM,
            originXM = state.originPose?.xM
                ?: (-state.width * state.resolutionM / 2.0),
            originYM = state.originPose?.yM
                ?: (-state.height * state.resolutionM / 2.0),
        )
        grid.importInt8(state.cells.copyOf())
        MapFileCodec.save(
            path = path,
            grid = grid,
            pose = state.lastRobotPose ?: Pose2D.IDENTITY,
            session = state.sessionId,
            epoch = state.originEpoch ?: 0L,
            boot = state.boot,
            originId = state.originId,
            mapId = path.nameWithoutExtension,
            compress = false,
            now = clock(),
        )
    }

    private fun terminalToken(phase: ExplorePhase, reason: String): String = when (phase) {
        ExplorePhase.COMPLETE -> "COMPLETED"
        // PARTIAL means the map is usable but some frontier was blacklisted or walled
        // off; it is a terminal state and keeps its own token so the archive does not
        // present an unfinished room as a finished one.
        ExplorePhase.PARTIAL -> "PARTIAL"
        // The coordinator has no separate USER_CANCEL phase: an operator cancellation is
        // STOPPED with reason OPERATOR_STOP, every other STOPPED reason is a plain stop.
        ExplorePhase.STOPPED -> if (reason == "OPERATOR_STOP") "USER_CANCEL" else "STOPPED"
        ExplorePhase.FAILED -> "FAILED"
        else -> "STOPPED"
    }

    private companion object {
        val TERMINAL_PHASES = setOf(
            ExplorePhase.COMPLETE, ExplorePhase.PARTIAL, ExplorePhase.STOPPED, ExplorePhase.FAILED,
        )
        const val DRAFT_INTERVAL_MS = 10_000L
        const val DRAFT_MIN_NEW_FREE_CELLS = 20
        const val MAP_MIN_KNOWN_FREE_CELLS = 20
    }
}
