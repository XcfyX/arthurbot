package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.DeadReckoningOdometry
import dev.mibot.core.navigation.mapping.DeskewedBeam
import dev.mibot.core.navigation.mapping.EkfPoseTracker2D
import dev.mibot.core.navigation.mapping.LidarSweepProcessor
import dev.mibot.core.navigation.mapping.MapVersionSnapshot
import dev.mibot.core.navigation.mapping.MultiFrameBranchAndBoundRelocalizer
import dev.mibot.core.navigation.mapping.PersistenceOccupancyGrid
import dev.mibot.core.navigation.mapping.PoseGraphSlamBackend
import dev.mibot.core.navigation.mapping.TimedDeskewedSweep
import dev.mibot.core.navigation.mapping.VisualPlacePrior
import dev.mibot.core.navigation.mapping.GaussNewtonScanMatcher
import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.IdentityScanMatcher
import dev.mibot.core.navigation.mapping.InvalidMapFileException
import dev.mibot.core.navigation.mapping.LidarRelocalizer
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.LidarSweepParser
import dev.mibot.core.navigation.mapping.LoadedMap
import dev.mibot.core.navigation.mapping.MapFileCodec
import dev.mibot.core.navigation.mapping.MapLibraryStore
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.OdometrySample
import dev.mibot.core.navigation.mapping.OdometryUpdate
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.core.navigation.mapping.RelocalizeResult
import dev.mibot.core.navigation.mapping.SavedMapMeta
import dev.mibot.core.navigation.mapping.SweepDropReason
import dev.mibot.core.navigation.mapping.SweepMapper
import dev.mibot.core.navigation.mapping.UnsupportedMapVersionException
import dev.mibot.core.navigation.planning.AStarLocalReplanner
import dev.mibot.core.navigation.planning.BlockageReport
import dev.mibot.core.navigation.planning.FrontierCluster
import dev.mibot.core.navigation.planning.FrontierExplorer
import dev.mibot.core.navigation.planning.FrontierOptions
import dev.mibot.core.navigation.planning.FrontierReason
import dev.mibot.core.navigation.planning.FrontierResult
import dev.mibot.core.navigation.planning.GlobalPathPlanner
import dev.mibot.core.navigation.planning.InflationMode
import dev.mibot.core.navigation.planning.LidarBlockageDetector
import dev.mibot.core.navigation.planning.LocalReplanOutcome
import dev.mibot.core.navigation.planning.LocalReplanRequest
import dev.mibot.core.navigation.planning.ObstacleRecoveryMachine
import dev.mibot.core.navigation.planning.PlanErrorCode
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlanCostmapBuilder
import dev.mibot.core.navigation.planning.isFreeCell
import dev.mibot.core.navigation.planning.PlanResult
import dev.mibot.core.navigation.planning.PlannedWaypoint
import dev.mibot.core.navigation.planning.RecoveryAction
import dev.mibot.core.navigation.planning.RecoveryState
import dev.mibot.core.navigation.planning.RecoveryStatus
import dev.mibot.core.navigation.planning.ReturnHomePlanner
import dev.mibot.core.navigation.planning.WorldPoint
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/**
 * One facade over the Phase 1 navigation stack: `SweepMapper` (occupancy grid
 * + odometry pose) -> `GlobalPathPlanner` -> `LidarBlockageDetector` +
 * `ObstacleRecoveryMachine` (through `AStarLocalReplanner`) -> `FrontierExplorer`
 * / `ReturnHomePlanner`, plus MBT-MAP/1 save/load.
 *
 * Design boundary (contract §12):
 * - The facade only produces *evidence, routes and suggestions*. It never
 *   issues motion, never touches STOP / watchdog / leases / ARM / limits, and
 *   a planned path is not a drive permit.
 * - Inputs are pushed in by the caller (`onOdometry`, `onLidarApi`,
 *   `onTelemetryLidar` or `onSweep`) and the caller drives time with `tick`.
 *   There is no internal timer and no device I/O; the only file access is the
 *   explicit `saveMap` / `loadMap`.
 * - Every public method is serialized on one monitor and returns immutable
 *   data, so a UI thread may call [snapshot] and hold the result while the
 *   telemetry thread keeps feeding frames.
 *
 * Not wired into `RobotViewModel` or any UI: the app may construct one
 * controller and push its existing telemetry into it (see delivery report).
 */
class NavigationController(private val config: NavigationConfig = NavigationConfig()) {

    private val lock = Any()

    private val ekfPoseTracker = EkfPoseTracker2D().apply {
        reset(config.odometry.initialPose)
    }
    private var persistenceGrid = PersistenceOccupancyGrid(
        width = config.width,
        height = config.height,
        resolutionM = config.resolutionM,
        originXM = config.effectiveOriginXM,
        originYM = config.effectiveOriginYM,
        config = config.persistenceMapConfig,
    )
    private var poseGraphSlam = PoseGraphSlamBackend(
        width = config.width,
        height = config.height,
        resolutionM = config.resolutionM,
        originXM = config.effectiveOriginXM,
        originYM = config.effectiveOriginYM,
    )
    private val bnbRelocalizer = MultiFrameBranchAndBoundRelocalizer()
    private var mapper: SweepMapper = newMapper(config.odometry.initialPose, initialGrid = null)

    private val planner = GlobalPathPlanner()
    private val detector = LidarBlockageDetector(config.blockageLimits)
    private val recovery = ObstacleRecoveryMachine(config.recoveryConfig)
    private val replanner = AStarLocalReplanner(planner)
    private val frontier = FrontierExplorer()
    private val homePlanner = ReturnHomePlanner(planner)
    private val relocalizer = LidarRelocalizer(
        mount = config.lidarMount,
        deskewEnabled = config.deskewEnabled,
        filterFlyingPixels = config.filterFlyingPixels,
    )

    private var revision = 0L
    private var poseFromMap = false
    private var relocalized = false
    private var lastFullSweep: LidarSweep? = null
    private var lastBlockage: BlockageReport? = null
    private var lastFullFrameAtMs: Long? = null

    private var currentPath: List<PlannedWaypoint>? = null
    private var currentGoal: WorldPoint? = null
    private var lastPlanFailure: PlanFailure? = null
    private var frontierTarget: FrontierCluster? = null
    private var frontierReason: FrontierReason? = null

    private var lastError: NavigationError? = null
    private var mapId: String? = null
    private var counters = FrameCounters()

    init {
        require(config.effectiveOriginXM.isFinite() && config.effectiveOriginYM.isFinite()) {
            "grid origin must be finite"
        }
    }

    // ---------------------------------------------------------------- ingest

    /**
     * Feeds one encoder + IMU sample. Timestamp regressions and >250 ms gaps are
     * refused by the mapper's odometry, never invented across.
     */
    fun onOdometry(sample: OdometrySample): OdometryUpdate =
        synchronized(lock) { ingestOdometry(sample) }

    /** Convenience for the firmware's `counts[4]` epoch counters. */
    fun onEncoderCounts(
        counts: IntArray,
        atMs: Long,
        imuHeadingRad: Double? = null,
    ): OdometryUpdate = onOdometry(OdometrySample(counts, atMs, imuHeadingRad))

    /**
     * Feeds an externally computed pose (higher-level fusion, scan match, an
     * authoritative source outside this process) as the mapping frame. Encoder
     * integration is not run for this sample; [resetClock] adopts the pose as a
     * new baseline so a clock restart is not counted as travelled distance.
     */
    fun onExternalPose(
        pose: Pose2D,
        atMs: Long,
        resetClock: Boolean = false,
    ): OdometryUpdate = synchronized(lock) { ingestExternalPose(pose, atMs, resetClock) }

    /**
     * The full `/api/lidar` document (`points` or `ranges`). The mapper gate —
     * freshness, bin count, ordering, pose skew, coverage — decides whether it
     * reaches the grid.
     */
    fun onLidarApi(json: String, receivedAtMs: Long): SweepIngestResult =
        synchronized(lock) { ingestFullFrame(json, receivedAtMs) }

    /**
     * The compact WS telemetry `lidar` summary: health/freshness/epoch
     * bookkeeping only, never cells. Cheap, so never throttled.
     */
    fun onTelemetryLidar(json: String, receivedAtMs: Long): SweepIngestResult =
        synchronized(lock) { ingestSummaryFrame(json, receivedAtMs) }

    /** Direct sweep input (a future app adapter may already hold a parsed sweep). */
    fun onSweep(
        sweep: LidarSweep,
        receivedAtMs: Long = sweep.receivedAtMs,
    ): SweepIngestResult = synchronized(lock) {
        if (throttled(receivedAtMs)) dropResult(FrameRejectReason.THROTTLED)
        else processSweep(sweep)
    }

    // -------------------------------------------------------------- planning

    /**
     * Plans a global route to [goal] from the current odometry pose. A failure
     * is returned with a concrete [PlanErrorCode] and clears the current path;
     * it is never an empty path.
     */
    fun planTo(
        goal: WorldPoint,
        atMs: Long = 0L,
        options: PlanOptions = config.planOptions,
    ): PlanResult = synchronized(lock) { planToLocked(goal, atMs, options) }

    /**
     * Picks the next frontier target and (by default) plans a route to it.
     * Reachability comes from the explorer's own distance field; the route
     * itself is still the global planner's decision.
     */
    fun exploreNext(
        atMs: Long = 0L,
        planRoute: Boolean = true,
        options: FrontierOptions = config.frontierOptions,
    ): FrontierResult = synchronized(lock) { exploreNextLocked(atMs, planRoute, options) }

    /**
     * WP-B2: retire one committed frontier goal for this session.
     *
     * Only the coordinator (or an operator-facing caller) reports a *real* failure; a
     * single report is a cooldown and a second inside the same neighbourhood is permanent,
     * exactly like [FrontierExplorer.blacklist].
     */
    fun blacklistFrontierTarget(cell: GridCell, atMs: Long? = null): Unit = synchronized(lock) {
        if (atMs == null) frontier.blacklist(cell) else frontier.blacklist(cell, atMs)
        bump()
    }

    /**
     * WP-B2: read-only straight-line recheck of the current segment.
     *
     * Uses the same HARD inflation as the planner, so a "clear" answer here means the
     * chassis could follow the segment without crossing a known obstacle/unknown cell.
     * The start cell itself is exempt because it is the body's current position, which
     * the mapper never writes. It never creates a route or a motion permit.
     */
    fun isStraightLineClear(
        from: Pose2D,
        to: WorldPoint,
        radiusM: Double = config.planOptions.robotRadiusM,
    ): Boolean = synchronized(lock) { straightLineClearLocked(from, to, radiusM) }

    private fun straightLineClearLocked(from: Pose2D, to: WorldPoint, radiusM: Double): Boolean {
        if (!from.isFinite || !to.isFinite || !radiusM.isFinite() || radiusM < 0.0) return false
        val startCell = mapper.grid.worldToCell(from.xM, from.yM) ?: return false
        val goalCell = mapper.grid.worldToCell(to.xM, to.yM) ?: return false
        val costmap = PlanCostmapBuilder.build(
            grid = mapper.grid,
            robotRadiusM = radiusM,
            overlay = emptyList(),
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
        )
        val startIndex = startCell.y * costmap.width + startCell.x
        var x = startCell.x
        var y = startCell.y
        val targetX = goalCell.x
        val targetY = goalCell.y
        val dx = kotlin.math.abs(targetX - x)
        val dy = -kotlin.math.abs(targetY - y)
        val sx = if (x < targetX) 1 else -1
        val sy = if (y < targetY) 1 else -1
        var error = dx + dy
        while (true) {
            val index = y * costmap.width + x
            if (index != startIndex && !costmap.isFreeCell(unknownTraversable = false, index)) {
                return false
            }
            if (x == targetX && y == targetY) return true
            val twice = 2 * error
            if (twice >= dy) { error += dy; x += sx }
            if (twice <= dx) { error += dx; y += sy }
        }
    }

    /** Plans the way back to the recorded start pose (auto-recorded at first pose by default). */    fun planReturnHome(
        atMs: Long = 0L,
        options: PlanOptions = config.planOptions,
    ): PlanResult = synchronized(lock) { planReturnHomeLocked(atMs, options) }

    /** Records the current pose as the return-home reference. */
    fun rememberHomeNow(): Boolean = synchronized(lock) {
        val pose = poseOrNull()
        if (pose == null) {
            false
        } else {
            val ok = rememberHome(pose)
            if (ok) bump()
            ok
        }
    }

    /**
     * Records the return-home pose and writes that standing cell as FREE.
     * The mapper never observes the cell under the chassis, so without this
     * write the departure cell stays UNKNOWN and the return trip cannot even
     * accept its own goal. The write never overwrites occupied evidence.
     */
    private fun rememberHome(pose: Pose2D): Boolean {
        val ok = homePlanner.rememberStart(pose)
        if (ok) {
            mapper.grid.worldToCell(pose.xM, pose.yM)?.let { cell ->
                mapper.grid.markStandingCellFree(cell.x, cell.y)
            }
        }
        return ok
    }

    fun clearHome() = synchronized(lock) {
        homePlanner.clearHome()
        bump()
    }

    // ------------------------------------------------------------------ time

    /**
     * Advances the local-avoidance state machine for the newest sweep and,
     * when the machine asks for it, runs one replan. [atMs] is the caller's
     * monotonic wall clock; the blockage detector uses it to age the sweep.
     * Only an active route is guarded: while idle the machine stays CLEAR and
     * the snapshot still reports the raw blockage observation.
     */
    fun tick(atMs: Long): NavigationSnapshot = synchronized(lock) { tickLocked(atMs) }

    /** Explicit recovery after a STUCK report was surfaced upward. */
    fun resetRecovery(): RecoveryStatus = synchronized(lock) {
        val status = recovery.reset()
        bump()
        status
    }

    // ----------------------------------------------------------- persistence

    /**
     * Writes the current grid + pose as an MBT-MAP/1 file. The file carries the
     * firmware epoch (`boot`/`originId`) seen in the latest full sweep so a
     * later load can refuse a foreign epoch.
     */
    fun saveMap(
        path: File,
        atMs: Long = 0L,
        compress: Boolean = false,
        now: Instant = Instant.now(),
    ): MapSaveResult = synchronized(lock) { saveMapLocked(path, atMs, compress, now) }

    /**
     * Replaces the live map with an MBT-MAP/1 file. Version, encoding, body and
     * geometry are validated first; a version or geometry mismatch leaves the
     * live map untouched and returns the matching error code. The file's epoch
     * is compared with the one seen in the live stream when both are known.
     */
    fun loadMap(path: File, atMs: Long = 0L): MapLoadResult =
        synchronized(lock) { loadMapLocked(path, atMs) }

    // ------------------------------------------------------------------ read

    /** Latest pose when one is trustworthy: odometry baseline first, then a loaded map pose. */
    fun pose(): Pose2D? = synchronized(lock) { poseOrNull() }

    fun isRelocalized(): Boolean = synchronized(lock) { relocalized }

    /**
     * Immediately freezes incremental map updates (e.g. after uncommanded lift/tilt, kidnapped move,
     * or ESP reboot) so misaligned sweeps can never overwrite the saved map before re-localization.
     */
    fun invalidateLocalization() = synchronized(lock) {
        relocalized = false
        bump()
    }

    /** Result of a consistency-gated live sweep integration into a relocalized saved map. */
    data class SafeMapUpdateResult(
        val integrated: Boolean,
        val consistencyScore: Double,
        val hitFraction: Double,
        val poseSuspect: Boolean,
        val reason: String,
    )

    /**
     * Map-corruption guard for live updates on a relocalized saved map:
     * verifies the incoming scan agrees with the existing occupancy grid at the current pose BEFORE
     * mutating the grid. If the scan disagrees (kidnapped robot / hand displacement / large drift),
     * the sweep is dropped without touching the map and `poseSuspect = true` signals auto-relocalize.
     */
    fun ingestSweepIfConsistent(
        json: String,
        receivedAtMs: Long,
        minScore: Double = 0.36,
        minHitFraction: Double = 0.40,
        allowMapWrite: Boolean = true,
    ): SafeMapUpdateResult = synchronized(lock) {
        if (!relocalized) {
            return@synchronized SafeMapUpdateResult(false, 0.0, 0.0, true, "NOT_RELOCALIZED")
        }
        val currentPose = poseOrNull()
            ?: return@synchronized SafeMapUpdateResult(false, 0.0, 0.0, true, "NO_POSE")
        val sweep = try {
            LidarSweepParser.parseApi(json, receivedAtMs)
        } catch (_: RuntimeException) {
            return@synchronized SafeMapUpdateResult(false, 0.0, 0.0, false, "MALFORMED_INPUT")
        }
        if (!sweep.hasRanges) {
            return@synchronized SafeMapUpdateResult(false, 0.0, 0.0, false, "NO_RANGES")
        }
        val (score, hitFrac) = relocalizer.scorePoseConsistency(sweep, mapper.grid, currentPose)
        if (score < minScore || hitFrac < minHitFraction) {
            // Fast cached-likelihood-field local correlative tracking rescue (±0.35m / ±20°)
            // before declaring poseSuspect — prevents losing lock under normal driving odom drift.
            val localFix = relocalizer.relocalizeLocal(
                sweep = sweep,
                grid = mapper.grid,
                priorPose = currentPose,
                maxPosWindowM = 0.35,
                maxYawWindowDeg = 20.0,
            )
            val fixedPose = localFix.pose
            if (localFix.accepted && fixedPose != null) {
                val odom = sweep.pairedPose ?: mapper.odometry.pose
                mapper.adoptRelocalizedPose(
                    mapPose = fixedPose,
                    rawOdom = odom,
                    boot = sweep.boot,
                    originId = sweep.originId,
                    atMs = sweep.sweepAtMs,
                )
                poseFromMap = false
                lastFullSweep = sweep
                bump()
                return@synchronized SafeMapUpdateResult(
                    integrated = false,
                    consistencyScore = localFix.score,
                    hitFraction = localFix.hitFraction,
                    poseSuspect = false,
                    reason = "LOCAL_TRACK_RECOVERED",
                )
            }
            return@synchronized SafeMapUpdateResult(
                integrated = false,
                consistencyScore = score,
                hitFraction = hitFrac,
                poseSuspect = true,
                reason = "SCAN_MAP_MISMATCH",
            )
        }
        if (!allowMapWrite || score < 0.58 || hitFrac < 0.62) {
            val refined = mapper.refinePoseOnly(sweep) { candidate ->
                val (newScore, newHit) = relocalizer.scorePoseConsistency(sweep, mapper.grid, candidate)
                newScore + 0.02 >= score && newHit + 0.03 >= hitFrac
            }
            if (refined != null && refined.accepted) {
                bump()
                return@synchronized SafeMapUpdateResult(
                    integrated = false,
                    consistencyScore = score,
                    hitFraction = hitFrac,
                    poseSuspect = false,
                    reason = "POSE_REFINED_ONLY",
                )
            }
            // When sharp-grid GN did not accept and consistency is below high-confidence lock,
            // run a tight cached-likelihood-field local tracking pass (±0.25m / ±15°) to keep drift bounded.
            if (!allowMapWrite && score < 0.68) {
                val localFix = relocalizer.relocalizeLocal(
                    sweep = sweep,
                    grid = mapper.grid,
                    priorPose = currentPose,
                    maxPosWindowM = 0.25,
                    maxYawWindowDeg = 15.0,
                )
                val fixedPose = localFix.pose
                if (localFix.accepted && fixedPose != null && localFix.score > score + 0.02) {
                    val odom = sweep.pairedPose ?: mapper.odometry.pose
                    mapper.adoptRelocalizedPose(
                        mapPose = fixedPose,
                        rawOdom = odom,
                        boot = sweep.boot,
                        originId = sweep.originId,
                        atMs = sweep.sweepAtMs,
                    )
                    poseFromMap = false
                    lastFullSweep = sweep
                    bump()
                    return@synchronized SafeMapUpdateResult(
                        integrated = false,
                        consistencyScore = localFix.score,
                        hitFraction = localFix.hitFraction,
                        poseSuspect = false,
                        reason = "LOCAL_TRACK_REFINED",
                    )
                }
            }
            return@synchronized SafeMapUpdateResult(
                integrated = false,
                consistencyScore = score,
                hitFraction = hitFrac,
                poseSuspect = false,
                reason = "POSE_OK_NO_WRITE",
            )
        }
        val res = processSweep(sweep)
        SafeMapUpdateResult(
            integrated = res.accepted,
            consistencyScore = score,
            hitFraction = hitFrac,
            poseSuspect = false,
            reason = if (res.accepted) "OK" else (res.dropReason?.name ?: "DROPPED"),
        )
    }

    fun <T> readGrid(block: (OccupancyGrid) -> T): T = synchronized(lock) { block(mapper.grid) }

    /** Read-only immutable snapshot of the whole stack. */
    fun snapshot(): NavigationSnapshot = synchronized(lock) { snapshotLocked() }

    // ------------------------------------------------------------- internals

    private fun ingestOdometry(sample: OdometrySample): OdometryUpdate {
        val update = mapper.onOdometry(sample)
        counters = if (update.accepted) {
            counters.copy(odometryAccepted = counters.odometryAccepted + 1)
        } else {
            counters.copy(odometryRejected = counters.odometryRejected + 1)
        }
        if (update.accepted) {
            if (config.recordHomeOnFirstPose && homePlanner.homePose == null &&
                update.pose.isFinite
            ) {
                rememberHome(update.pose)
            }
            bump()
        }
        return update
    }

    private fun ingestExternalPose(
        pose: Pose2D,
        atMs: Long,
        resetClock: Boolean,
    ): OdometryUpdate {
        val update = mapper.onExternalPose(pose, atMs, resetClock)
        counters = if (update.accepted) {
            counters.copy(odometryAccepted = counters.odometryAccepted + 1)
        } else {
            counters.copy(odometryRejected = counters.odometryRejected + 1)
        }
        if (update.accepted) {
            if (config.recordHomeOnFirstPose && homePlanner.homePose == null &&
                update.pose.isFinite
            ) {
                rememberHome(update.pose)
            }
            bump()
        }
        return update
    }

    private fun ingestFullFrame(json: String, receivedAtMs: Long): SweepIngestResult {
        if (throttled(receivedAtMs)) return dropResult(FrameRejectReason.THROTTLED)
        val sweep = try {
            LidarSweepParser.parseApi(json, receivedAtMs)
        } catch (e: RuntimeException) {
            counters = counters.copy(framesMalformed = counters.framesMalformed + 1)
            bump()
            return dropResult(FrameRejectReason.MALFORMED_INPUT)
        }
        return processSweep(sweep)
    }

    private fun ingestSummaryFrame(json: String, receivedAtMs: Long): SweepIngestResult {
        val sweep = try {
            LidarSweepParser.parseTelemetryLidar(json, receivedAtMs)
        } catch (e: RuntimeException) {
            counters = counters.copy(framesMalformed = counters.framesMalformed + 1)
            bump()
            return dropResult(FrameRejectReason.MALFORMED_INPUT)
        }
        return processSweep(sweep)
    }

    private fun processSweep(sweep: LidarSweep): SweepIngestResult {
        if (sweep.hasRanges) {
            lastFullSweep = sweep
            if (sweep.receivedAtMs > 0) lastFullFrameAtMs = sweep.receivedAtMs
        }
        val result = mapper.onSweep(sweep)
        if (result.restartedEpoch) onEpochRestart()
        if (result.accepted && result.pose != null && sweep.hasRanges) {
            if (config.persistenceMapEnabled || config.poseGraphSlamEnabled) {
                val beams = LidarSweepProcessor.extractBeams(
                    sweep = sweep,
                    maxRangeM = mapper.grid.maxRangeM,
                    mount = config.lidarMount,
                    deskewEnabled = config.deskewEnabled,
                    filterFlyingPixels = config.filterFlyingPixels,
                )
                if (config.persistenceMapEnabled) {
                    persistenceGrid.integrateBeams(result.pose, beams, highConfidenceLocked = relocalized)
                    if (relocalized) {
                        mapper.grid.importInt8(persistenceGrid.exportInt8(structuralOnly = false))
                    }
                }
                if (config.poseGraphSlamEnabled) {
                    poseGraphSlam.maybeAddKeyframe(result.pose, beams, sweep.sweepAtMs)
                }
            }
        }
        counters = if (result.accepted) {
            counters.copy(sweepsAccepted = counters.sweepsAccepted + 1)
        } else {
            counters.copy(sweepsDropped = counters.sweepsDropped + 1)
        }
        bump()
        return SweepIngestResult(
            accepted = result.accepted,
            dropReason = result.reason,
            rejectReason = null,
            restartedEpoch = result.restartedEpoch,
            pose = result.pose ?: poseOrNull(),
            stats = result.stats,
        )
    }

    private fun dropResult(reason: FrameRejectReason): SweepIngestResult {
        if (reason == FrameRejectReason.THROTTLED) {
            counters = counters.copy(framesThrottled = counters.framesThrottled + 1)
        }
        bump()
        return SweepIngestResult(
            accepted = false,
            dropReason = if (reason == FrameRejectReason.MALFORMED_INPUT) {
                SweepDropReason.MALFORMED_INPUT
            } else {
                null
            },
            rejectReason = reason,
            restartedEpoch = false,
            pose = poseOrNull(),
            stats = null,
        )
    }

    private fun exploreNextLocked(
        atMs: Long,
        planRoute: Boolean,
        options: FrontierOptions,
    ): FrontierResult {
        val pose = poseOrNull()
        if (pose == null) {
            frontierReason = FrontierReason.INVALID_POSE
            frontierTarget = null
            bump()
            return FrontierResult.Complete(
                FrontierReason.INVALID_POSE, emptyList(), 0.0)
        }
        val result = frontier.explore(mapper.grid, pose, options)
        frontierReason = result.reason
        frontierTarget = (result as? FrontierResult.Target)?.selected
        bump()
        if (result is FrontierResult.Target && planRoute) {
            planToLocked(result.selected.targetWorld, atMs, config.planOptions)
        }
        return result
    }

    private fun planReturnHomeLocked(atMs: Long, options: PlanOptions): PlanResult {
        val pose = poseOrNull()
        if (pose == null) {
            val failure = PlanResult.Failure(
                PlanErrorCode.INVALID_REQUEST,
                "尚未获得位姿（无里程计基线且未加载地图），拒绝在没有位姿时规划",
            )
            recordPlanFailure(failure, atMs)
            return failure
        }
        val result = homePlanner.planReturn(mapper.grid, pose, selfCellPlanOptions(options))
        when (result) {
            is PlanResult.Success -> {
                val home = homePlanner.homePose
                currentPath = result.waypoints
                currentGoal = home?.let { WorldPoint(it.xM, it.yM) }
                lastPlanFailure = null
                recovery.reset()
                bump()
            }
            is PlanResult.Failure -> recordPlanFailure(result, atMs)
        }
        return result
    }

    private fun planToLocked(goal: WorldPoint, atMs: Long, options: PlanOptions): PlanResult {
        val pose = poseOrNull()
        if (pose == null) {
            val failure = PlanResult.Failure(
                PlanErrorCode.INVALID_REQUEST,
                "尚未获得位姿（无里程计基线且未加载地图），拒绝在没有位姿时规划",
            )
            recordPlanFailure(failure, atMs)
            return failure
        }
        val result = planner.plan(mapper.grid, pose, goal, selfCellPlanOptions(options))
        when (result) {
            is PlanResult.Success -> {
                currentPath = result.waypoints
                currentGoal = goal
                lastPlanFailure = null
                recovery.reset()
                bump()
            }
            is PlanResult.Failure -> recordPlanFailure(result, atMs)
        }
        return result
    }

    /**
     * The facade's start pose is the robot's actual position, so its start cell is a known
     * self-cell even though the mapper never writes it. This is the one explicit UNKNOWN
     * exemption; a bare [PlanOptions] no longer grants it automatically.
     */
    private fun selfCellPlanOptions(options: PlanOptions): PlanOptions =
        options.copy(allowUnknownStart = true)

    private fun recordPlanFailure(failure: PlanResult.Failure, atMs: Long) {
        currentPath = null
        currentGoal = null
        lastPlanFailure = PlanFailure(failure.code, failure.detail, atMs)
        bump()
    }

    private fun tickLocked(atMs: Long): NavigationSnapshot {
        val pose = poseOrNull()
        val path = currentPath
        val goal = currentGoal
        val heading = if (pose != null && path != null) headingTowardPath(pose, path) else 0.0
        val report = detector.detect(lastFullSweep, heading, atMs)
        lastBlockage = report

        if (pose != null && path != null && goal != null) {
            recovery.observe(report, atMs)
            val status = recovery.tick(atMs)
            if (status.action == RecoveryAction.REPLAN) {
                val outcome = replanner.replan(
                    LocalReplanRequest(
                        grid = mapper.grid,
                        robotPose = pose,
                        goal = goal,
                        sweep = lastFullSweep,
                        headingRobotRad = heading,
                        nowMs = atMs,
                        planOptions = selfCellPlanOptions(config.planOptions),
                        blockageLimits = config.blockageLimits,
                    )
                )
                recovery.onReplan(outcome, atMs)
                when (outcome) {
                    is LocalReplanOutcome.Replanned -> {
                        currentPath = outcome.path
                        lastPlanFailure = null
                    }
                    is LocalReplanOutcome.Failed -> {
                        lastPlanFailure = PlanFailure(outcome.code, outcome.detail, atMs)
                    }
                }
            }
            if (recovery.status.state == RecoveryState.STUCK) {
                // A stuck episode must not leave a route a caller could follow.
                currentPath = null
                currentGoal = null
            }
        }
        bump()
        return snapshotLocked()
    }

    /** The firmware changed boot/origin: everything tied to the old epoch is dropped. */
    private fun onEpochRestart() {
        poseFromMap = false
        currentPath = null
        currentGoal = null
        lastPlanFailure = null
        frontierTarget = null
        frontierReason = null
        frontier.clearBlacklist()
        recovery.reset()
        homePlanner.clearHome()
        bump()
    }

    private fun saveMapLocked(
        path: File,
        atMs: Long,
        compress: Boolean,
        now: Instant,
    ): MapSaveResult {
        val pose = poseOrNull()
            ?: return saveError(
                MapPersistenceError.NO_POSE, "尚未获得位姿，无法保存地图", atMs,
            )
        val sweep = lastFullSweep
        return try {
            val header = MapFileCodec.save(
                path = path,
                grid = mapper.grid,
                pose = pose,
                session = sweep?.session ?: 0L,
                epoch = sweep?.epoch ?: 0L,
                boot = sweep?.boot,
                originId = sweep?.originId,
                mapId = mapId ?: UUID.randomUUID().toString(),
                compress = compress,
                now = now,
            )
            mapId = header.mapId
            bump()
            MapSaveResult.Saved(header, path.absolutePath, path.length().toInt())
        } catch (e: IOException) {
            saveError(
                MapPersistenceError.IO_ERROR,
                "写地图失败：${e.message ?: e.javaClass.simpleName}",
                atMs,
            )
        } catch (e: RuntimeException) {
            saveError(
                MapPersistenceError.IO_ERROR,
                "写地图失败：${e.message ?: e.javaClass.simpleName}",
                atMs,
            )
        }
    }

    private fun loadMapLocked(path: File, atMs: Long): MapLoadResult {
        if (!path.exists() || !path.isFile) {
            return loadError(
                MapPersistenceError.NOT_FOUND, "地图文件不存在：${path.absolutePath}", atMs,
            )
        }
        val bytes = try {
            path.readBytes()
        } catch (e: IOException) {
            return loadError(
                MapPersistenceError.IO_ERROR,
                "读地图失败：${e.message ?: e.javaClass.simpleName}",
                atMs,
            )
        }
        val loaded = try {
            MapFileCodec.decode(bytes)
        } catch (e: UnsupportedMapVersionException) {
            return loadError(MapPersistenceError.VERSION_MISMATCH, e.message ?: "地图版本不受支持", atMs)
        } catch (e: InvalidMapFileException) {
            return loadError(MapPersistenceError.INVALID_FILE, e.message ?: "地图文件损坏", atMs)
        } catch (e: IOException) {
            return loadError(MapPersistenceError.INVALID_FILE, e.message ?: "地图文件无法解压", atMs)
        } catch (e: RuntimeException) {
            return loadError(MapPersistenceError.INVALID_FILE, e.message ?: "地图文件无法解析", atMs)
        }

        try {
            MapFileCodec.ensureCompatible(
                loaded.header, config.resolutionM, config.width, config.height)
        } catch (e: UnsupportedMapVersionException) {
            return loadError(
                MapPersistenceError.VERSION_MISMATCH, e.message ?: "地图版本不受支持", atMs)
        } catch (e: InvalidMapFileException) {
            return loadError(
                MapPersistenceError.GEOMETRY_MISMATCH, e.message ?: "地图几何与当前栅格不一致", atMs)
        }

        val seenBoot = lastFullSweep?.boot
        val seenOrigin = lastFullSweep?.originId
        val fileBoot = loaded.header.boot
        val fileOrigin = loaded.header.originId
        if (seenBoot != null && seenOrigin != null && fileBoot != null && fileOrigin != null &&
            (seenBoot != fileBoot || seenOrigin != fileOrigin)
        ) {
            return loadError(
                MapPersistenceError.EPOCH_MISMATCH,
                "地图属于 boot=$fileBoot/origin=$fileOrigin，" +
                    "当前视频流为 boot=$seenBoot/origin=$seenOrigin",
                atMs,
            )
        }

        mapper = newMapper(loaded.pose, initialGrid = loaded.grid)
        poseFromMap = true
        lastFullSweep = null
        lastBlockage = null
        lastFullFrameAtMs = null
        currentPath = null
        currentGoal = null
        lastPlanFailure = null
        frontierTarget = null
        frontierReason = null
        frontier.clearBlacklist()
        recovery.reset()
        homePlanner.clearHome()
        rememberHome(loaded.pose)
        mapId = loaded.header.mapId.ifBlank { null }
        lastError = null
        bump()
        return MapLoadResult.Loaded(
            header = loaded.header,
            width = loaded.grid.width,
            height = loaded.grid.height,
            resolutionM = loaded.grid.resolutionM,
            pose = loaded.pose,
        )
    }

    /**
     * Loads a saved map across reboot/move boundaries so [relocalize] can match
     * live lidar scans against it. Unlike [loadMap], epoch mismatch is allowed
     * because relocalization will re-bind `map <- odom`.
     */
    fun loadSavedMapForRelocalization(loaded: LoadedMap, atMs: Long = 0L) = synchronized(lock) {
        loaded.grid.enableDynamicOverlay()
        mapper = newMapper(loaded.pose, initialGrid = loaded.grid)
        persistenceGrid = PersistenceOccupancyGrid(
            width = loaded.grid.width,
            height = loaded.grid.height,
            resolutionM = loaded.grid.resolutionM,
            originXM = loaded.grid.originXM,
            originYM = loaded.grid.originYM,
            config = config.persistenceMapConfig,
        ).apply {
            importFromOccupancyGrid(loaded.grid)
        }
        poseGraphSlam = PoseGraphSlamBackend(
            width = loaded.grid.width,
            height = loaded.grid.height,
            resolutionM = loaded.grid.resolutionM,
            originXM = loaded.grid.originXM,
            originYM = loaded.grid.originYM,
        )
        ekfPoseTracker.reset(loaded.pose)
        poseFromMap = true
        relocalized = false
        lastFullSweep = null
        lastBlockage = null
        lastFullFrameAtMs = null
        currentPath = null
        currentGoal = null
        lastPlanFailure = null
        frontierTarget = null
        frontierReason = null
        frontier.clearBlacklist()
        recovery.reset()
        homePlanner.clearHome()
        rememberHome(loaded.pose)
        mapId = loaded.header.mapId.ifBlank { null }
        lastError = null
        bump()
    }

    /**
     * Runs global 2D lidar relocalization against the current occupancy grid.
     * When accepted, aligns `map <- odom` so subsequent sweeps, Goto and
     * ReturnHome operate cleanly in the loaded map frame even after the robot
     * was picked up, moved, or rebooted.
     */
    fun relocalize(sweep: LidarSweep, rawOdom: Pose2D? = null): RelocalizeResult = synchronized(lock) {
        val result = relocalizer.relocalize(sweep, mapper.grid)
        if (result.accepted && result.pose != null) {
            val odom = rawOdom ?: sweep.pairedPose ?: mapper.odometry.pose
            mapper.adoptRelocalizedPose(
                mapPose = result.pose,
                rawOdom = odom,
                boot = sweep.boot,
                originId = sweep.originId,
                atMs = sweep.sweepAtMs,
            )
            poseFromMap = false
            relocalized = true
            lastFullSweep = sweep
            bump()
        }
        result
    }

    /**
     * Adopts an externally computed relocalized pose (e.g. visual or multi-frame BnB)
     * and marks localization as locked in the loaded map frame.
     */
    fun adoptExternalRelocalizedPose(
        mapPose: Pose2D,
        rawOdom: Pose2D,
        boot: Long = 0L,
        originId: Long = 0L,
        atMs: Long = 0L,
    ) = synchronized(lock) {
        mapper.adoptRelocalizedPose(
            mapPose = mapPose,
            rawOdom = rawOdom,
            boot = boot,
            originId = originId,
            atMs = atMs,
        )
        ekfPoseTracker.reset(mapPose)
        poseFromMap = false
        relocalized = true
        bump()
    }

    /** Extracts deskewed beams using this controller's configured LiDAR mount and filters. */
    fun extractDeskewedBeams(sweep: LidarSweep): List<DeskewedBeam> =
        LidarSweepProcessor.extractBeams(
            sweep = sweep,
            maxRangeM = synchronized(lock) { mapper.grid.maxRangeM },
            mount = config.lidarMount,
            deskewEnabled = config.deskewEnabled,
            filterFlyingPixels = config.filterFlyingPixels,
        )

    /**
     * Runs multi-frame Branch-and-Bound relocalization against the structural wall layer
     * (ignoring transient clutter), optionally accelerated by a gimbal-compensated visual prior.
     */
    fun relocalizeMultiFrameBnb(
        observations: List<TimedDeskewedSweep>,
        visualPrior: VisualPlacePrior? = null,
        rawOdom: Pose2D? = null,
    ): RelocalizeResult = synchronized(lock) {
        val targetGrid = if (config.persistenceMapEnabled) {
            persistenceGrid.toStructuralRelocGrid()
        } else {
            mapper.grid
        }
        val result = bnbRelocalizer.relocalize(
            sweeps = observations,
            grid = targetGrid,
            visualPrior = visualPrior,
        )
        if (result.accepted && result.pose != null) {
            val odom = rawOdom ?: observations.lastOrNull()?.odomPose ?: mapper.odometry.pose
            val atMs = observations.lastOrNull()?.timestampMs ?: 0L
            mapper.adoptRelocalizedPose(
                mapPose = result.pose,
                rawOdom = odom,
                atMs = atMs,
            )
            ekfPoseTracker.reset(result.pose)
            poseFromMap = false
            relocalized = true
            bump()
        }
        result
    }

    /**
     * Runs Branch-and-Bound loop-closure detection + SE(2) LM pose-graph optimization
     * OFF the controller mutex, then briefly locks to rebuild the occupancy grid cleanly
     * from keyframes (eliminating double walls without stalling live telemetry).
     */
    fun optimizePoseGraphAndRebuildMap(): Boolean {
        val snap = synchronized(lock) {
            if (!config.poseGraphSlamEnabled) return false
            poseGraphSlam.snapshotGraph()
        }
        val solvedPair = PoseGraphSlamBackend.solveSnapshot(snap) ?: return false
        val (solved, loopEdge) = solvedPair
        if (!solved.converged) return false
        synchronized(lock) {
            poseGraphSlam.applyOptimizationResult(solved.optimizedPoses, loopEdge)
            val rebuilt = poseGraphSlam.rebuildPersistenceMap(config.persistenceMapConfig)
            persistenceGrid = rebuilt
            mapper.grid.importInt8(rebuilt.exportInt8(structuralOnly = false))
            solved.optimizedPoses.lastOrNull()?.let { latestPose ->
                mapper.adoptRelocalizedPose(latestPose, mapper.odometry.pose)
                ekfPoseTracker.reset(latestPose)
            }
            bump()
        }
        return true
    }

    /** Commits a verified snapshot into the rolling 3-version [PersistenceOccupancyGrid] ring. */
    fun commitVerifiedMapSnapshot(label: String = "verified", atMs: Long = 0L): MapVersionSnapshot =
        synchronized(lock) {
            persistenceGrid.commitVerifiedSnapshot(timestampMs = atMs, label = label)
        }

    /** Rolls back both [persistenceGrid] and [mapper.grid] to the specified (or latest) snapshot. */
    fun rollbackMapSnapshot(versionId: Long? = null): Boolean = synchronized(lock) {
        val ok = persistenceGrid.rollbackToSnapshot(versionId)
        if (ok) {
            mapper.grid.importInt8(persistenceGrid.exportInt8(structuralOnly = false))
            bump()
        }
        ok
    }

    /** Saves the current high-resolution 5 cm grid into [MapLibraryStore]. */
    fun saveToLibrary(
        store: MapLibraryStore,
        name: String,
        autoSaved: Boolean = false,
        existingId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SavedMapMeta? = synchronized(lock) {
        val pose = poseOrNull() ?: Pose2D.IDENTITY
        if (mapper.grid.observedFraction() <= 0.0) return@synchronized null
        val meta = store.saveMap(
            name = name,
            grid = mapper.grid,
            pose = pose,
            autoSaved = autoSaved,
            boot = lastFullSweep?.boot,
            originId = lastFullSweep?.originId,
            existingId = existingId,
            nowMs = nowMs,
        )
        mapId = meta.id
        bump()
        meta
    }

    private fun saveError(
        code: MapPersistenceError,
        detail: String,
        atMs: Long,
    ): MapSaveResult.Failed {
        lastError = NavigationError(code, detail, atMs)
        bump()
        return MapSaveResult.Failed(code, detail)
    }

    private fun loadError(
        code: MapPersistenceError,
        detail: String,
        atMs: Long,
    ): MapLoadResult.Failed {
        lastError = NavigationError(code, detail, atMs)
        bump()
        return MapLoadResult.Failed(code, detail)
    }

    private fun newMapper(initialPose: Pose2D, initialGrid: OccupancyGrid?): SweepMapper {
        val grid = initialGrid ?: OccupancyGrid(
            width = config.width,
            height = config.height,
            resolutionM = config.resolutionM,
            originXM = config.effectiveOriginXM,
            originYM = config.effectiveOriginYM,
        )
        return SweepMapper(
            grid = grid,
            odometry = DeadReckoningOdometry(
                countsPerMeter = config.odometry.countsPerMeter,
                trackWidthM = config.odometry.trackWidthM,
                maxGapMs = config.odometry.maxGapMs,
                initialPose = initialPose,
            ),
            // Until Q1 this constructor argument was not passed at all, so every
            // sweep was drawn at the raw firmware pose (IdentityScanMatcher).
            scanMatcher = if (config.scanMatchingEnabled) {
                GaussNewtonScanMatcher(
                    config = config.gaussNewtonLimits,
                    mount = config.lidarMount,
                    deskewEnabled = config.deskewEnabled,
                    filterFlyingPixels = config.filterFlyingPixels,
                )
            } else {
                IdentityScanMatcher
            },
            gateLimits = config.sweepGateLimits,
            poseCorrectionEnabled = config.scanMatchingEnabled,
            lidarMount = config.lidarMount,
            deskewEnabled = config.deskewEnabled,
            filterFlyingPixels = config.filterFlyingPixels,
            maxStationarySweepsAtAnchor = config.maxStationarySweepsAtAnchor,
            ekfPoseTracker = if (config.ekfPoseFusionEnabled) ekfPoseTracker else null,
        )
    }

    private fun poseOrNull(): Pose2D? {
        val mappingPose = mapper.mappingPose
        if (mappingPose != null) return mappingPose
        if (poseFromMap) return mapper.odometry.pose
        return null
    }

    private fun throttled(receivedAtMs: Long): Boolean {
        val minInterval = config.minFrameIntervalMs
        if (minInterval <= 0L) return false
        val last = lastFullFrameAtMs ?: return false
        return receivedAtMs >= last && receivedAtMs - last < minInterval
    }

    private fun headingTowardPath(pose: Pose2D, path: List<PlannedWaypoint>): Double {
        val target = path.firstOrNull { waypoint ->
            val dx = waypoint.xM - pose.xM
            val dy = waypoint.yM - pose.yM
            dx * dx + dy * dy > MIN_TARGET_DISTANCE_SQ
        } ?: path.lastOrNull() ?: return 0.0
        return PoseMath.angleDelta(pose.yawRad, PoseMath.bearingTo(pose, target.xM, target.yM))
    }

    private fun statusLocked(): NavigationStatus = when {
        recovery.status.state == RecoveryState.STUCK -> NavigationStatus.STUCK
        recovery.status.state == RecoveryState.REPLANNING -> NavigationStatus.REPLANNING
        recovery.status.state == RecoveryState.BLOCKED -> NavigationStatus.BLOCKED
        currentPath != null -> NavigationStatus.NAVIGATING
        poseOrNull() != null -> NavigationStatus.MAPPING
        else -> NavigationStatus.IDLE
    }

    private fun snapshotLocked(): NavigationSnapshot {
        val grid = mapper.grid
        return NavigationSnapshot(
            revision = revision,
            status = statusLocked(),
            pose = poseOrNull(),
            poseAtMs = mapper.mappingPoseAtMs,
            grid = GridSnapshot(
                width = grid.width,
                height = grid.height,
                resolutionM = grid.resolutionM,
                originXM = grid.originXM,
                originYM = grid.originYM,
                observedFraction = grid.observedFraction(),
                revision = revision,
                cells = grid.exportInt8(),
            ),
            currentPath = currentPath?.toList(),
            currentGoal = currentGoal,
            lastPlanFailure = lastPlanFailure,
            frontierTarget = frontierTarget,
            frontierReason = frontierReason,
            blockage = lastBlockage,
            recovery = recovery.status,
            lastError = lastError,
            mapId = mapId,
            homeRecorded = homePlanner.homePose != null,
            frames = counters,
            fusedDistanceM = mapper.fusedDistanceM,
            fusedLinearMps = mapper.fusedLinearMps,
            fusedAngularRadPs = mapper.fusedAngularRadPs,
            fusedTrail = mapper.fusedTrailSnapshot(),
            relocalized = relocalized,
        )
    }

    private fun bump() {
        revision++
    }

    private companion object {
        const val MIN_TARGET_DISTANCE_SQ = 0.05 * 0.05
    }
}
