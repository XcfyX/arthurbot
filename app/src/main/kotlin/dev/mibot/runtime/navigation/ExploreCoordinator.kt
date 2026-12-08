package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.facade.GridSnapshot
import dev.mibot.core.navigation.facade.NavigationConfig
import dev.mibot.core.navigation.facade.NavigationController
import dev.mibot.core.navigation.facade.NavigationOdometryConfig
import dev.mibot.core.navigation.facade.NavigationSnapshot
import dev.mibot.core.navigation.planning.FrontierCluster
import dev.mibot.core.navigation.planning.FrontierOptions
import dev.mibot.core.navigation.planning.ContactObstacleOverlay
import dev.mibot.core.navigation.planning.FrontierReason
import dev.mibot.core.navigation.planning.FrontierResult
import dev.mibot.core.navigation.planning.InferredContact
import dev.mibot.core.navigation.planning.MotionContactDetector
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlannedWaypoint
import dev.mibot.core.navigation.planning.SmoothTrajectoryOptions
import dev.mibot.core.navigation.planning.SmoothTrajectoryPlanner
import dev.mibot.core.navigation.planning.WorldPoint
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.esp.StopCallerTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Operator-facing exploration phase. It is separate from the device NAV-HTTP/1 status.
 *
 * [PARTIAL] exists because "no reachable frontier left" and "every remaining frontier
 * is blacklisted or walled off" are different outcomes: the first is a finished map,
 * the second is a map with rooms the robot could not enter.
 */
internal enum class ExplorePhase { IDLE, RUNNING, PAUSED, COMPLETE, PARTIAL, FAILED, STOPPED }

internal data class ExploreStatus(
    val phase: ExplorePhase = ExplorePhase.IDLE,
    val detail: String = "",
    /** The real FrontierReason / firmware / App failure token behind [detail]. */
    val reason: String = "",
    val goalsSent: Int = 0,
    val observedFraction: Double? = null,
    val frontierX: Double? = null,
    val frontierY: Double? = null,
    val lastGoalResult: String = "",
)

/** One freshly validated ESP `/api/odom` pose in the same local frame the lidar uses. */
internal data class ExploreOdom(
    val pose: Pose2D,
    val sampledAtMs: Long,
    val boot: Long?,
    val originId: Long?,
)

/** Result of starting the FM1828 session, preserving the firmware's own token. */
internal sealed interface ExploreLidarStart {
    data class Started(val code: String) : ExploreLidarStart
    data class Failed(val code: String, val detail: String) : ExploreLidarStart
}

/**
 * One live map frame of the exploration round, pushed to the UI.
 *
 * It is a view of the coordinator's own `NavigationController` snapshot (the
 * same grid the frontier planner uses), not a second map: the UI therefore
 * never shows a device map that disagrees with the route being executed.
 */
internal data class ExploreLiveMapFrame(
    val revision: Long,
    val grid: GridSnapshot,
    val pose: Pose2D?,
    val path: List<PlannedWaypoint>,
    val frontier: WorldPoint?,
    val fusedDistanceM: Double = 0.0,
    val fusedLinearMps: Double = 0.0,
    val fusedAngularRadPs: Double = 0.0,
    val fusedTrail: List<Pose2D> = emptyList(),
)

/** How a "no target left" report must be classified. Pure, so it is testable without a robot. */
internal enum class NoTargetOutcome {
    /** Nothing reachable left and enough of the room is actually mapped. */
    COMPLETE,

    /** Frontiers exist but are blacklisted or walled off: the map is usable, the room is not finished. */
    PARTIAL,

    /** Too little of the space is mapped for "no frontier" to mean anything. */
    TOO_LITTLE_AREA,

    /** No accepted sweep or no locked target: there is no exploration evidence at all. */
    NO_EVIDENCE,
}

/**
 * Completion classification for the no-frontier case.
 *
 * Deliberately *not* based on `observedFraction`: that ratio's denominator includes
 * the area outside the walls, which never becomes known, so a fixed fraction is
 * unreachable by construction. Topology plus a mapped-area floor replaces it.
 */
internal fun classifyNoTarget(
    reason: FrontierReason,
    knownFreeAreaM2: Double,
    blacklistedClusters: Int,
    sweepsAccepted: Long,
    targetsLocked: Int,
    minKnownFreeAreaM2: Double,
): NoTargetOutcome = when {
    reason == FrontierReason.COVERAGE_COMPLETE -> NoTargetOutcome.COMPLETE
    knownFreeAreaM2 < minKnownFreeAreaM2 -> NoTargetOutcome.TOO_LITTLE_AREA
    blacklistedClusters > 0 || reason == FrontierReason.NONE_REACHABLE -> NoTargetOutcome.PARTIAL
    sweepsAccepted <= 0L || targetsLocked <= 0 -> NoTargetOutcome.NO_EVIDENCE
    else -> NoTargetOutcome.COMPLETE
}

/**
 * The exploration loop's read-only inputs. A fake implementation can feed a
 * synthetic sweep and odometry in JVM tests; the App adapter uses NavHttpClient.
 */
internal interface ExploreSensorSource {
    suspend fun ensureLidarStarted(): ExploreLidarStart
    suspend fun readOdom(): ExploreOdom?
    /** Raw `/api/lidar` document, passed to the mapper's own gate/parser. */
    suspend fun readLidarDocument(): String?
    /**
     * `/api/lidar/map/info` summary: the MOVE-end acceptedSweeps/freshness contract.
     * A source without it (tests, older firmware) returns null and the coordinator records the
     * timeout instead of inventing sweep evidence.
     */
    suspend fun readLidarMapInfo(): LidarMapInfo? = null
}

/** Transport-neutral view of the finite-goal link's ownership/STOP evidence. */
internal data class ExploreLinkState(
    val connected: Boolean,
    val ready: Boolean,
    val stopped: Boolean,
    val fault: Boolean,
    val armed: Boolean,
    val holding: Boolean,
    val foreignOwner: Boolean,
    val identityConflict: Boolean,
    val boot: Long?,
    val stopCounter: Long?,
    /** C1 random firmware bootId (the reconciler's reboot identity); null when not reported. */
    val firmwareBootId: Long? = null,
)

/**
 * The one motion interface exploration may use. It is the same persisted,
 * send-once finite-goal path as the vision controller; exploration never
 * constructs a second command surface.
 */
internal interface ExploreTransport {
    fun linkState(): ExploreLinkState
    suspend fun reconcilePending(): Boolean
    suspend fun sendGoalOnce(id: Int, command: String): EspTaskSubmission
    suspend fun readGoalById(id: Int): JSONObject?
    fun completeGoal(id: Int)
    /**
     * WP-C2: read-only STATUS evidence for a goal whose submission result was UNKNOWN.
     * Null means "no usable STATUS this poll"; it is never treated as "goal not enqueued".
     */
    suspend fun readGoalStatusEvidence(): ExploreGoalEvidence? = null
    fun stop(callerTag: StopCallerTag, explicitGlobalStop: Boolean = false)
}

/**
 * Pure conversion: one pruned waypoint -> one incremental finite step.
 *
 * WP-A2 contract (2026-12-02 locked):
 * - only TURN and MOVE are produced; exploration never emits ARC in this batch;
 * - |Δθ| > [DEFAULT_ALIGN_TOLERANCE_DEG] (15°) -> one TURN, clamped to
 *   [DEFAULT_MAX_SINGLE_TURN_DEG] (90°); a larger bearing is split over
 *   successive steps because the coordinator re-plans after each FINISHED;
 * - |Δθ| <= 15° -> one MOVE capped at [MAX_MOVE_MM_UNCALIBRATED] (800 mm) or
 *   [MAX_MOVE_MM_CALIBRATED] (1000 mm) once the chassis geometry is calibrated.
 *   This batch ships with `geometryCalibrated = false`.
 *
 * The firmware executes exactly this one step; the App re-reads pose and lidar
 * between steps, so the old 30° sweep slicing and the arc-sweep guard are gone.
 */
internal object ExploreGoalSteps {
    const val DEFAULT_ALIGN_TOLERANCE_DEG = 15.0
    /** Locked single-turn ceiling; 91–180° is deliberately split until on-car calibration. */
    const val DEFAULT_MAX_SINGLE_TURN_DEG = 90
    const val MAX_MOVE_MM_UNCALIBRATED = 800
    const val MAX_MOVE_MM_CALIBRATED = 1000
    const val MIN_SINGLE_MOVE_MM = 10

    fun maxMoveMmFor(geometryCalibrated: Boolean): Int =
        if (geometryCalibrated) MAX_MOVE_MM_CALIBRATED else MAX_MOVE_MM_UNCALIBRATED

    /**
     * Exactly one step: a [EspFiniteGoal.Step.Turn] when the heading error is
     * outside the 15° switch threshold, otherwise a capped
     * [EspFiniteGoal.Step.Move]. Never returns an invalid zero-length/zero-angle
     * step or an arc.
     */
    fun plan(
        pose: Pose2D,
        targetX: Double,
        targetY: Double,
        maxMoveMm: Int = MAX_MOVE_MM_UNCALIBRATED,
        pwm: Int,
        alignToleranceDeg: Double = DEFAULT_ALIGN_TOLERANCE_DEG,
        maxSingleTurnDeg: Int = DEFAULT_MAX_SINGLE_TURN_DEG,
        geometryCalibrated: Boolean = false,
    ): List<EspFiniteGoal.Step> {
        if (!pose.isFinite || !targetX.isFinite() || !targetY.isFinite()) return emptyList()
        val dx = targetX - pose.xM
        val dy = targetY - pose.yM
        val distance = hypot(dx, dy)
        if (!distance.isFinite() || distance <= 0.0) return emptyList()
        val bearingDeg = Math.toDegrees(PoseMath.angleDelta(pose.yawRad, atan2(dy, dx)))
        if (!bearingDeg.isFinite()) return emptyList()

        if (abs(bearingDeg) <= alignToleranceDeg) {
            // The calibrated switch itself sets the 1000 mm ceiling; the explicit
            // maxMoveMm still caps the uncalibrated 800 mm case.
            val cap = if (geometryCalibrated) MAX_MOVE_MM_CALIBRATED
            else min(maxMoveMm, MAX_MOVE_MM_UNCALIBRATED)
            val moveMm = min(distance * 1000.0, cap.toDouble()).roundToInt()
            if (moveMm < MIN_SINGLE_MOVE_MM) return emptyList()
            return listOf(EspFiniteGoal.Step.Move(moveMm, pwm))
        }

        val capDeg = maxSingleTurnDeg.coerceIn(1, 180)
        val turn = bearingDeg.roundToInt().coerceIn(-capDeg, capDeg)
        return if (turn == 0) emptyList() else listOf(EspFiniteGoal.Step.Turn(turn))
    }
}

/**
 * Laser-frontier exploration coordinator.
 *
 * WP-A2/B2/C2 (2026-12-02):
 * - one committed [ActiveTarget] is driven with TURN/MOVE steps and re-planned
 *   toward the same frontier, never silently switched to another cluster;
 * - a target is released only by arrival, "already swept clear", unreachable,
 *   no progress, or two consecutive real step failures;
 * - a MOVE step waits (bounded) for the ESP's acceptedSweeps to advance before
 *   the next decision; a TURN step does not;
 * - an UNKNOWN submission enters a read-only RECONCILING state against the
 *   ESP STATUS (bootId/stopCounter/activeGoalId/lastFinishedGoalId) before any
 *   motion decision;
 * - every STOP this coordinator sends is tagged with a [StopCallerTag].
 *
 * It feeds the device's own `/api/odom` pose and `/api/lidar` sweep into the
 * existing core `NavigationController` and sends one incremental
 * `EspFiniteGoal` step at a time through the existing persisted finite-goal
 * transport. It never writes PWM and never creates a new sender.
 *
 * Stop semantics:
 * - operator STOP cancels this round immediately and no further goal is sent;
 * - a lost control link pauses dispatch and resumes the same round after the
 *   link returns (the pending ESP task ID is queried, never replayed);
 * - a real STOP / motion-epoch change ends the round.
 *
 * The coordinator only produces evidence and finite goals. The ESP's own
 * limits, STOP and goal deadline remain the physical authority.
 */
internal class ExploreCoordinator(
    private val scope: CoroutineScope,
    private val sensors: ExploreSensorSource,
    private val transport: ExploreTransport,
    private val now: () -> Long,
    private val preflight: () -> String?,
    private val stopConfirmed: () -> Boolean,
    private val authorityToken: () -> Long,
    private val config: NavigationConfig = NavigationConfig(
        planOptions = PlanOptions(robotRadiusM = 0.20),
        frontierOptions = FrontierOptions(passabilityRadiusM = 0.20),
    ),
    /**
     * Sensor poll interval. Aligned to the radar's actual revolution time rather than a
     * round 150 ms: the FM1828 completes a sweep in ~200 ms (measured 148 revolutions in
     * 30 s), so anything faster re-reads the same sweep and only burns HTTP sockets. The
     * ESP exposes 7 of them (ruling #547 Q5); polling at the physical period halves the
     * request count without losing a sweep.
     */
    private val sensorPollMs: Long = 200L,
    private val goalPollMs: Long = 250L,
    private val linkRetryMs: Long = 500L,
    private val maxGoals: Int = 200,
    private val maxMoveMm: Int = ExploreGoalSteps.MAX_MOVE_MM_UNCALIBRATED,
    /** Locked 90° per TURN for this batch; configurable for the later ±180° on-car calibration step. */
    private val maxSingleTurnDeg: Int = ExploreGoalSteps.DEFAULT_MAX_SINGLE_TURN_DEG,
    /** Chassis geometry is still a DATASHEET_PLACEHOLDER in this batch; 1000 mm stays locked until calibrated. */
    private val geometryCalibrated: Boolean = false,
    private val pwm: Int = 90,
    private val goalTimeoutMs: Long = 25_000L,
    private val firstPoseTimeoutMs: Long = 10_000L,
    private val firstSweepTimeoutMs: Long = 15_000L,
    /**
     * Read once per round, so flipping the switch takes effect on the next start
     * without rebuilding the coordinator or reinstalling the App. This matters
     * because the FM1828 only starts once per power cycle: comparing A/B runs must
     * happen inside a single power session.
     */
    private val scanMatchingEnabled: () -> Boolean = { config.scanMatchingEnabled },
    private val trace: ExploreTraceSink = NoopExploreTraceSink,
    /** Invoked once when an exploration round finishes with a usable 5 cm map (COMPLETE/PARTIAL). */
    private val onRoundMapReady: ((NavigationController, ExploreStatus) -> Unit)? = null,
    /** Optional sink to mirror motion-inferred contact obstacles onto the shared visual obstacle map. */
    private val onContactObstacleDetected: ((InferredContact) -> Unit)? = null,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val mutable = MutableStateFlow(ExploreStatus())
    val status: StateFlow<ExploreStatus> = mutable.asStateFlow()

    private val liveMapMutable = MutableStateFlow<ExploreLiveMapFrame?>(null)

    /** The round's live grid/pose/route/frontier, throttled to <= 1 frame per 250 ms. */
    val liveMap: StateFlow<ExploreLiveMapFrame?> = liveMapMutable.asStateFlow()
    @Volatile private var liveMapRevision = Long.MIN_VALUE
    @Volatile private var liveMapAtMs = Long.MIN_VALUE

    private var job: Job? = null

    /** The controller of the running round, so a terminal state can still publish its last map. */
    @Volatile private var activeSession: NavigationController? = null

    @Volatile private var stopRequested = false
    @Volatile private var traceRoundActive = false
    private var authorizedToken = 0L
    private var authorizedBoot: Long? = null
    private var authorizedStopCounter: Long? = null

    /** Returns false only when the round was refused before any motion could start. */
    fun start(settledStopCounter: Long?): Boolean = synchronized(lock) {
        if (job?.isActive == true) return@synchronized false
        preflight()?.let { return@synchronized fail(it, "PREFLIGHT_REFUSED") }
        val link = transport.linkState()
        linkRefusal(link)?.let { return@synchronized fail(it, detailCode(link)) }
        if (!stopConfirmed()) {
            return@synchronized fail("STOP 尚未确认；请先确认 ESP 已停止", "STOP_NOT_CONFIRMED")
        }
        // WO-Q3: the baseline is the counter the STOP handshake proved settled (both links advanced
        // past their pre-handshake values), never the merely-current sample. Taking the live value
        // let a handshake that only had the transport ACK lock the old counter, and the first
        // post-settlement sample then looked like an external STOP (ESP_STOP with goalsSent = 0).
        if (settledStopCounter == null) {
            return@synchronized fail(
                "STOP 计数未在握手后落账，拒绝启动",
                "STOP_COUNTER_NOT_SETTLED",
            )
        }
        authorizedToken = authorityToken()
        authorizedBoot = link.boot
        authorizedStopCounter = settledStopCounter
        stopRequested = false
        liveMapMutable.value = null
        liveMapRevision = Long.MIN_VALUE
        liveMapAtMs = Long.MIN_VALUE
        mutable.value = ExploreStatus(phase = ExplorePhase.RUNNING, detail = "启动中",
            reason = "STARTED")
        trace.startRound(JSONObject()
            .put("authorizedBoot", authorizedBoot ?: JSONObject.NULL)
            .put("authorizedStopCounter", authorizedStopCounter ?: JSONObject.NULL)
            .put("maxMoveMm", maxMoveMm)
            .put("geometryCalibrated", geometryCalibrated)
            .put("maxSingleTurnDeg", maxSingleTurnDeg)
            .put("alignToleranceDeg", ExploreGoalSteps.DEFAULT_ALIGN_TOLERANCE_DEG)
            .put("pwm", pwm)
            .put("goalTimeoutMs", goalTimeoutMs)
            .put("passabilityRadiusM", config.frontierOptions.passabilityRadiusM))
        traceRoundActive = true
        job = scope.launch(Dispatchers.Default) { runLoop() }
        true
    }

    /** Stop before a manual gesture; never send an old exploration goal afterwards. */
    fun cancelForManualTakeover(): Boolean {
        val active = synchronized(lock) { job?.isActive == true }
        if (active) {
            stop()
            return true
        }
        return false
    }

    fun stop() {
        val active = synchronized(lock) { job?.isActive == true }
        if (!active) return
        stopRequested = true
        job?.cancel()
        transport.stop(StopCallerTag.EXPLORE_CANCEL, explicitGlobalStop = true)
        trace.record("STOP_SENT", JSONObject()
            .put("verb", "STOP")
            .put("callerTag", StopCallerTag.EXPLORE_CANCEL.name)
            .put("reason", "OPERATOR_STOP"))
        mutable.value = mutable.value.copy(
            phase = ExplorePhase.STOPPED,
            detail = "人工停止",
            reason = "OPERATOR_STOP",
            frontierX = null,
            frontierY = null,
        )
        publishLiveMapForced()
        endTraceRound()
    }

    fun close() = stop()

    // ------------------------------------------------------------------ loop

    private suspend fun runLoop() {
        var controller: NavigationController? = null
        var activeTarget: ActiveTarget? = null
        var pendingId = 0
        var pendingSince = 0L
        var pendingStep: EspFiniteGoal.Step? = null
        var pendingSteps: List<EspFiniteGoal.Step> = emptyList()
        var pendingPoseBefore: Pose2D? = null
        var pendingStepTarget: PlannedWaypoint? = null
        var pendingSweepBaseline: Long? = null
        val contactOverlay = ContactObstacleOverlay()
        var queuedDetourStep: EspFiniteGoal.Step? = null
        var goalLive = false
        var goalsSent = 0
        var targetsLocked = 0
        var firstSweepAt = now()
        // Set after an ESP reboot so the next /api/odom sample restarts the facade clock
        // instead of inventing travel across the new epoch.
        var pendingClockReset = false

        try {
            when (val started = sensors.ensureLidarStarted()) {
                is ExploreLidarStart.Started -> publish(ExplorePhase.RUNNING,
                    "激光会话已启动（${started.code}）", started.code)
                is ExploreLidarStart.Failed -> {
                    fail("激光会话启动失败：${started.code}${if (started.detail.isBlank()) "" else " · ${started.detail}"}",
                        started.code)
                    return
                }
            }
            if (!transport.reconcilePending()) {
                fail("上次 ESP 任务状态未查明；请按原任务 ID 复查后再开始", "PENDING_GOAL_UNKNOWN")
                return
            }

            val poseDeadline = now() + firstPoseTimeoutMs
            while (currentCoroutineContext().isActive && controller == null) {
                val odom = sensors.readOdom()
                if (odom != null) {
                    // Snapshot the switch once per round: a mid-round change must not
                    // swap the matcher under a half-built map.
                    val roundConfig = config.copy(scanMatchingEnabled = scanMatchingEnabled())
                    controller = NavigationController(
                        roundConfig.copy(odometry = NavigationOdometryConfig(
                            countsPerMeter = roundConfig.odometry.countsPerMeter,
                            trackWidthM = roundConfig.odometry.trackWidthM,
                            maxGapMs = roundConfig.odometry.maxGapMs,
                            initialPose = odom.pose,
                        )),
                    )
                    // The firmware pose is the only position input: feed it through the
                    // external-pose lane instead of reconstructing encoder counts.
                    controller.onExternalPose(odom.pose, odom.sampledAtMs, resetClock = true)
                    publish(ExplorePhase.RUNNING, "已取得 ESP 里程计位姿，等待激光扫掠",
                        "POSE_READY")
                    firstSweepAt = now()
                    break
                }
                if (now() > poseDeadline) {
                    fail("${firstPoseTimeoutMs}ms 内未取得 ESP 里程计位姿", "ODOM_TIMEOUT")
                    return
                }
                delay(sensorPollMs)
            }
            val session = controller ?: run {
                fail("无法建立导航地图控制器", "NO_CONTROLLER")
                return
            }
            activeSession = session

            while (currentCoroutineContext().isActive) {
                // A real STOP (runtime motion epoch) ends the round; a link drop
                // only pauses dispatch and resumes after reconnect.
                if (authorityToken() != authorizedToken) {
                    finish(ExplorePhase.STOPPED, "STOP 已触发，本轮结束", "MOTION_EPOCH_CHANGED")
                    return
                }
                val link = transport.linkState()
                if (!link.connected) {
                    publish(ExplorePhase.PAUSED, "控制链路断开，暂停下发；恢复后继续", "LINK_LOST")
                    delay(linkRetryMs)
                    continue
                }
                if (link.boot != null && authorizedBoot != null &&
                    link.boot != authorizedBoot) {
                    // The ESP restarted: the map/odometry epoch is new. The core
                    // mapper resets on the next sweep epoch; do not replay an old
                    // goal, and keep the round alive.
                    // The old persisted task ID belongs to the previous boot; the
                    // reboot removed it, so closing the record is not a replay.
                    if (pendingId > 0) transport.completeGoal(pendingId)
                    authorizedBoot = link.boot
                    authorizedStopCounter = link.stopCounter
                    pendingClockReset = true
                    activeTarget = null
                    pendingId = 0
                    goalLive = false
                    publish(ExplorePhase.PAUSED, "ESP 重启 ${authorizedBoot}，地图按新纪元重建后继续",
                        "ESP_REBOOT")
                    delay(linkRetryMs)
                    continue
                }
                // WO-Q3: a *strictly greater* counter is a real new STOP. A lagging link can report a
                // value below the settled baseline after the handshake; `!=` turned that cache lag
                // into a false ESP_STOP. A reboot keeps its own branch above (ESP_REBOOT).
                val currentCounter = link.stopCounter
                val baselineCounter = authorizedStopCounter
                if (link.boot != null && authorizedBoot != null &&
                    currentCounter != null && baselineCounter != null &&
                    currentCounter > baselineCounter) {
                    finish(ExplorePhase.STOPPED, "ESP STOP 计数变化，本轮结束", "ESP_STOP")
                    return
                }
                val linkProblem = linkRefusal(link)
                if (linkProblem != null) {
                    if (goalLive) {
                        transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                        goalLive = false
                        fail("运行条件变化：$linkProblem", detailCode(link))
                        return
                    }
                    publish(ExplorePhase.PAUSED, linkProblem, detailCode(link))
                    delay(linkRetryMs)
                    continue
                }
                if (!stopConfirmed()) {
                    if (goalLive) {
                        transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                        goalLive = false
                        fail("运行中 STOP 确认丢失，已 STOP", "STOP_NOT_CONFIRMED")
                        return
                    }
                    publish(ExplorePhase.PAUSED, "STOP 尚未确认，暂停下发", "STOP_NOT_CONFIRMED")
                    delay(linkRetryMs)
                    continue
                }
                val refusal = preflight()
                if (refusal != null) {
                    if (goalLive) {
                        transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                        goalLive = false
                        fail("运行条件变化：$refusal", "PREFLIGHT_REFUSED")
                        return
                    }
                    publish(ExplorePhase.PAUSED, refusal, "PREFLIGHT_REFUSED")
                    delay(linkRetryMs)
                    continue
                }

                // Sensors are read in the same cadence as the map. Reading the
                // sweep first and the pose immediately after keeps the mapper's
                // pose-to-sweep skew small.
                val document = sensors.readLidarDocument()
                val odom = sensors.readOdom()
                if (odom != null) {
                    val resetClock = pendingClockReset
                    pendingClockReset = false
                    session.onExternalPose(odom.pose, odom.sampledAtMs, resetClock = resetClock)
                }
                if (document != null) {
                    session.onLidarApi(document, now())
                } else if (now() - firstSweepAt > firstSweepTimeoutMs) {
                    fail("${firstSweepTimeoutMs}ms 内没有可读的 /api/lidar 文档", "LIDAR_TIMEOUT")
                    return
                }
                val preTick = session.snapshot()
                if (preTick.frames.sweepsAccepted == 0L &&
                    now() - firstSweepAt > firstSweepTimeoutMs) {
                    fail("激光帧未被建图门限接受（sweeps=0，可能无有效回波）", "LIDAR_NO_VALID_SWEEP")
                    return
                }
                val ticked = if (preTick.poseAtMs != null) session.tick(now()) else preTick
                if (ticked.status == dev.mibot.core.navigation.facade.NavigationStatus.STUCK) {
                    fail("路径持续受阻（STUCK），本轮结束", "STUCK")
                    return
                }
                publishLiveMap(ticked, activeTarget?.goalWorld)
                val awaitingFirstSweep = pendingId == 0 && ticked.frames.sweepsAccepted == 0L
                publish(ExplorePhase.RUNNING,
                    when {
                        pendingId > 0 -> "执行目标 $pendingId 中"
                        awaitingFirstSweep -> if (document == null) "等待首帧激光数据" else "等待有效激光建图帧"
                        else -> "建图与前沿选取"
                    },
                    when {
                        pendingId > 0 -> "GOAL_ACTIVE"
                        awaitingFirstSweep -> if (document == null) "WAITING_LIDAR" else "WAITING_VALID_SWEEP"
                        else -> "MAPPING"
                    },
                    observedFraction = ticked.grid.observedFraction)

                if (pendingId > 0) {
                    if (now() - pendingSince > goalTimeoutMs) {
                        transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                        goalLive = false
                        fail("有限目标 $pendingId 结果超时，已 STOP", "GOAL_TIMEOUT")
                        return
                    }
                    val response = transport.readGoalById(pendingId)
                    if (response != null && response.optBoolean("found", false) &&
                        response.optString("state") == "FINISHED") {
                        transport.completeGoal(pendingId)
                        val finishedId = pendingId
                        val plannedStep = pendingStep
                        val plannedSteps = pendingSteps
                        val plannedTarget = pendingStepTarget
                        val wasMove = plannedSteps.any {
                            it is EspFiniteGoal.Step.Move || it is EspFiniteGoal.Step.Arc
                        }
                        val success = response.optBoolean("success", false)
                        val reason = response.optString("reason", "UNKNOWN")
                        mutable.value = mutable.value.copy(lastGoalResult = response.toString())
                        pendingId = 0
                        pendingSteps = emptyList()
                        goalLive = false
                        // Re-sync the facade on the firmware's *post-step* pose before judging
                        // progress: the same sample that closed the goal is the evidence.
                        //
                        // Judge on `snapshot().pose`, never on `afterOdom.pose`. The snapshot
                        // returns the map<-odom corrected pose that the planner already used for
                        // `poseBefore`; reading the raw firmware pose here put two frames in one
                        // round, which showed up in trace as poseAfter.yaw=433.28 against the next
                        // poseBefore.yaw=336.81 for a straight 800 mm move. That mismatch rotated
                        // the map and left every frontier failing the clearance check.
                        val afterOdom = sensors.readOdom()
                        if (afterOdom != null) {
                            session.onExternalPose(afterOdom.pose, afterOdom.sampledAtMs)
                        }
                        val afterPose = session.snapshot().pose

                        // WP-A2: only a MOVE segment waits for a new accepted sweep.
                        if (wasMove) awaitPostMoveSweep(pendingSweepBaseline)

                        val latestOccupancy = dev.mibot.core.navigation.planning.GotoRoutePlanner
                            .occupancyOf(session.snapshot().grid)
                        val inferredContact = MotionContactDetector.evaluateStep(
                            poseBefore = pendingPoseBefore,
                            poseAfter = afterPose,
                            plannedSteps = plannedSteps,
                            firmwareReason = reason,
                            firmwareSuccess = success,
                            grid = latestOccupancy,
                            nowMs = now(),
                            robotRadiusM = config.planOptions.robotRadiusM,
                        )
                        if (inferredContact != null) {
                            contactOverlay.record(inferredContact, now())
                            onContactObstacleDetected?.invoke(inferredContact)
                            queuedDetourStep = afterPose?.let {
                                MotionContactDetector.planDetourBackoffStep(
                                    grid = latestOccupancy,
                                    pose = it,
                                    side = inferredContact.side,
                                )
                            }
                            activeTarget = null
                            publish(
                                ExplorePhase.RUNNING,
                                "探索中疑似顶到未探出低障（${inferredContact.side.label}，${inferredContact.reason}），已标记虚拟障碍并后退绕行",
                                "CONTACT_DETOUR",
                            )
                            delay(sensorPollMs)
                            continue
                        }

                        val headingRemainderDeg = remainingTurnDeg(plannedStep, plannedTarget, afterPose)
                        val accepted = success || (reason == "TURN_SHORT" &&
                            headingRemainderDeg != null &&
                            abs(headingRemainderDeg) <= ExploreGoalSteps.DEFAULT_ALIGN_TOLERANCE_DEG)
                        val current = activeTarget
                        var release: TargetRelease? = null
                        if (current != null) {
                            if (accepted) {
                                current.consecutiveRealFailures = 0
                            } else {
                                current.consecutiveRealFailures++
                            }
                            if (wasMove) current.moveStepsTaken++
                            // WP-B2 order: the segment-end judgements (swept-clear, arrival,
                            // LOS/replan/unreachable, no-progress) always run first. Two real
                            // failures are only the fallback, so a step that fails twice while the
                            // chassis is already at the goal must still release it as ARRIVED.
                            val segmentEnd = if (afterPose != null) {
                                evaluateSegmentEnd(session, current, afterPose)
                            } else {
                                null
                            }
                            release = stepEndRelease(
                                segmentEnd,
                                current.consecutiveRealFailures >= MAX_REAL_FAILURES,
                            )
                        }
                        trace.record("STEP_RESULT", JSONObject()
                            .put("goalId", finishedId)
                            .put("rawGoalJson", response.toString())
                            .put("poseAfter", poseJson(afterPose) ?: JSONObject.NULL)
                            .put("verdict", if (accepted) "DONE" else "REAL_FAIL")
                            .put("reason", reason)
                            .put("headingRemainderDeg", headingRemainderDeg ?: JSONObject.NULL)
                            .put("stepsPlanned", plannedStep?.let { describeStep(it) } ?: "")
                            .put("segmentRelease", release?.name ?: JSONObject.NULL)
                            .put("consecutiveRealFailures",
                                activeTarget?.consecutiveRealFailures ?: 0))
                        if (release != null && activeTarget != null) {
                            releaseTarget(session, activeTarget!!, release)
                            activeTarget = null
                        }
                        // A new sweep/pose is read on the next iteration before any
                        // further goal is planned.
                        delay(sensorPollMs)
                        continue
                    }
                    delay(goalPollMs)
                    continue
                }

                if (ticked.pose == null) {
                    publish(ExplorePhase.PAUSED, "等待有效位姿", "POSE_STALE")
                    delay(sensorPollMs)
                    continue
                }

                if (ticked.frames.sweepsAccepted == 0L) {
                    delay(sensorPollMs)
                    continue
                }

                if (activeTarget == null) {
                    when (val frontier = session.exploreNext(atMs = now(), planRoute = true)) {
                        is FrontierResult.Complete -> {
                            val terminal = handleNoTarget(frontier, ticked, targetsLocked)
                            if (terminal) return
                        }
                        is FrontierResult.Target -> {
                            val locked = lockTarget(session, frontier.selected, ticked.pose ?: continue)
                            if (locked == null) continue
                            activeTarget = locked
                            targetsLocked++
                            publish(ExplorePhase.RUNNING,
                                "锁定前沿目标 (%.2f, %.2f)，簇 ${frontier.selected.cellCount} 格"
                                    .format(frontier.selected.targetWorld.xM,
                                        frontier.selected.targetWorld.yM),
                                FrontierReason.FOUND.name,
                                observedFraction = frontier.observedFraction,
                                frontier = frontier.selected.targetWorld)
                        }
                    }
                    if (activeTarget == null) continue
                }

                val target = activeTarget ?: continue
                val snapshot = session.snapshot()
                val pose = snapshot.pose
                if (pose == null) {
                    publish(ExplorePhase.PAUSED, "等待有效位姿", "POSE_STALE")
                    delay(sensorPollMs)
                    continue
                }
                // Arrival is a physical fact and must stop driving even before a step; the
                // swept-clear / no-progress judgements are segment-end only (WP-B2).
                val goalPose = Pose2D(target.goalWorld.xM, target.goalWorld.yM, 0.0)
                if (PoseMath.distance(pose, goalPose) <= ExplorePathMath.FINAL_ARRIVAL_M) {
                    releaseTarget(session, target, TargetRelease.ARRIVED)
                    activeTarget = null
                    continue
                }
                val path = target.waypoints
                val nextIndex = ExplorePathMath.nextWaypointIndex(path, pose)
                if (nextIndex == null) {
                    releaseTarget(session, target, TargetRelease.ARRIVED)
                    activeTarget = null
                    continue
                }
                target.wpIndex = nextIndex
                val nextWaypoint = path[nextIndex]
                val baseExploreOccupancy = dev.mibot.core.navigation.planning.GotoRoutePlanner.occupancyOf(snapshot.grid)
                val exploreOccupancy = contactOverlay.overlayOnto(baseExploreOccupancy, now(), robotPose = pose)
                val detourNow = queuedDetourStep
                val steps = if (detourNow != null) {
                    queuedDetourStep = null
                    listOf(detourNow)
                } else {
                    val smoothPlan = SmoothTrajectoryPlanner.plan(
                        grid = exploreOccupancy,
                        pose = pose,
                        waypoints = path,
                        startIndex = nextIndex,
                        options = SmoothTrajectoryOptions(
                            robotRadiusM = config.planOptions.robotRadiusM,
                            pwm = pwm,
                            maxMoveMm = ExploreGoalSteps.maxMoveMmFor(geometryCalibrated).coerceAtMost(maxMoveMm),
                            maxSegments = 4,
                            maxHorizonM = 1.4,
                            maxSingleTurnDeg = maxSingleTurnDeg,
                        ),
                    )
                    smoothPlan?.steps ?: ExploreGoalSteps.plan(
                        pose = pose,
                        targetX = nextWaypoint.xM,
                        targetY = nextWaypoint.yM,
                        maxMoveMm = maxMoveMm,
                        pwm = pwm,
                        maxSingleTurnDeg = maxSingleTurnDeg,
                        geometryCalibrated = geometryCalibrated,
                    )
                }
                if (steps.isEmpty()) {
                    // At the 10 mm floor: treat the waypoint as reached and re-plan.
                    releaseTarget(session, target, TargetRelease.ARRIVED)
                    activeTarget = null
                    continue
                }
                if (goalsSent >= maxGoals) {
                    fail("本轮已下发 $maxGoals 个有限目标，停止以免无限循环", "GOAL_LIMIT")
                    return
                }
                val step = steps.first()
                val hasRollingStep = steps.any { it is EspFiniteGoal.Step.Move || it is EspFiniteGoal.Step.Arc }
                val id = random.nextInt(Int.MAX_VALUE - 1) + 1
                val command = EspFiniteGoal.encode(id, steps)
                if (command == null) {
                    fail("有限目标编码被拒绝：$steps", "GOAL_ENCODE_REJECTED")
                    return
                }
                // A2 baseline: the accepted-sweep count *before* this MOVE/ARC segment.
                pendingSweepBaseline = if (hasRollingStep) {
                    sensors.readLidarMapInfo()?.acceptedSweeps
                } else null
                trace.record("STEP_PLAN", JSONObject()
                    .put("goalId", id)
                    .put("stepIndex", goalsSent)
                    .put("frontier", JSONObject()
                        .put("x", target.goalWorld.xM)
                        .put("y", target.goalWorld.yM)
                        .put("cellX", target.goalCell.x)
                        .put("cellY", target.goalCell.y))
                    .put("poseBefore", poseJson(pose) ?: JSONObject.NULL)
                    .put("stepsEncoded", command)
                    .put("remainingPathM", ExplorePathMath.remainingPathM(path, nextIndex, pose))
                    .put("moveStepsTaken", target.moveStepsTaken))
                val submission = try {
                    transport.sendGoalOnce(id, command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail("提交有限目标异常：${e.javaClass.simpleName}，禁止自动重发",
                        "GOAL_SUBMIT_ERROR")
                    return
                }
                when (submission.state) {
                    EspTaskSubmissionState.ACCEPTED -> Unit
                    EspTaskSubmissionState.UNKNOWN -> {
                        // WP-C2: no blind resend. Reconcile read-only first.
                        when (val verdict = reconcileUnknownSubmission(
                            sentGoalId = id,
                            command = command,
                            sentBoot = link.firmwareBootId,
                            sentStopCounter = link.stopCounter,
                            poseBefore = pose,
                        )) {
                            is ReconcileVerdict.Active -> Unit
                            is ReconcileVerdict.Finished -> {
                                // The ESP finished it; the next loop reads the same
                                // result through the normal FINISHED path.
                                trace.record("RECONCILING_FINISHED", JSONObject()
                                    .put("goalId", id)
                                    .put("success", verdict.success)
                                    .put("reason", verdict.reason))
                            }
                            is ReconcileVerdict.StoppedByEsp -> {
                                finish(ExplorePhase.STOPPED,
                                    "对账判定 ESP 已 STOP：${verdict.detail}", "ESP_STOP")
                                return
                            }
                            is ReconcileVerdict.NotEnqueued, null -> Unit
                            is ReconcileVerdict.Failed -> {
                                if (verdict.code == "TRANSPORT_LOST") {
                                    // Replay this tagged STOP as soon as the link returns.
                                    trace.record("EXPLORE_LINK_LOST", JSONObject()
                                        .put("goalId", id)
                                        .put("callerTag", StopCallerTag.TRANSPORT_TIMEOUT.name))
                                    transport.stop(StopCallerTag.TRANSPORT_TIMEOUT,
                                        explicitGlobalStop = true)
                                }
                                fail("对账失败：${verdict.detail}", verdict.code)
                                return
                            }
                        }
                    }
                    EspTaskSubmissionState.REJECTED -> {
                        goalLive = false
                        fail("有限目标未被 ESP 接受：${submission.displayText()}",
                            submission.reason)
                        return
                    }
                }
                goalLive = true
                pendingId = id
                pendingSince = now()
                pendingStep = step
                pendingSteps = steps
                pendingPoseBefore = pose
                pendingStepTarget = nextWaypoint
                goalsSent++
                mutable.value = mutable.value.copy(goalsSent = goalsSent)
                publish(ExplorePhase.RUNNING,
                    "目标 $id 已下发：${describeStep(step)}",
                    "GOAL_SENT",
                    frontier = target.goalWorld)
                delay(goalPollMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("探索中断：${e.javaClass.simpleName}", "EXCEPTION")
        } finally {
            if (goalLive) {
                // The task may still be running on the ESP; the persisted ID is
                // queried by reconcilePending() on the next start, never resent.
                // An operator cancel keeps its own tag even on this second, idempotent STOP.
                transport.stop(
                    if (stopRequested) StopCallerTag.EXPLORE_CANCEL else StopCallerTag.TRANSPORT_TIMEOUT,
                    explicitGlobalStop = true,
                )
            }
            if (!stopRequested && mutable.value.phase !in TERMINAL) {
                mutable.value = mutable.value.copy(
                    phase = ExplorePhase.STOPPED,
                    detail = "探索已结束",
                    reason = "ENDED",
                    frontierX = null,
                    frontierY = null,
                )
                publishLiveMapForced()
                endTraceRound()
            }
            activeSession = null
        }
    }

    // -------------------------------------------------□ target lifecycle (B2)

    /** Commits one selected frontier as the round's target and measures its first path. */
    private fun lockTarget(
        session: NavigationController,
        frontier: FrontierCluster,
        pose: Pose2D,
    ): ActiveTarget? {
        val snapshot = session.snapshot()
        val path = snapshot.currentPath
        if (path.isNullOrEmpty()) {
            // The verdict: reachability is decided by whether a route exists.
            session.blacklistFrontierTarget(frontier.targetCell, now())
            trace.record("TARGET_UNREACHABLE", JSONObject()
                .put("cellX", frontier.targetCell.x)
                .put("cellY", frontier.targetCell.y)
                .put("reason", snapshot.lastPlanFailure?.code?.name ?: "NO_PATH"))
            return null
        }
        val remaining = ExplorePathMath.remainingPathM(path, 0, pose)
        return ActiveTarget(
            goalCell = frontier.targetCell,
            goalWorld = frontier.targetWorld,
            lockedAtMs = now(),
            lockedRemainingPathM = remaining,
            waypoints = path,
            wpIndex = 0,
        )
    }

    /**
     * WP-B2 segment-end judgement, in the verdict's fixed order:
     * swept-clear -> arrived -> (lineOfSight/replan/unreachable) -> no-progress ->
     * two real failures. Returns null when the target stays committed.
     */
    private fun evaluateSegmentEnd(
        session: NavigationController,
        target: ActiveTarget,
        pose: Pose2D,
    ): TargetRelease? {
        val snapshot = session.snapshot()
        // 1. The lidar already swept the goal area clear (<4 frontier cells within 5 cells).
        if (ExplorePathMath.sweptClear(snapshot.grid, target.goalCell)) {
            return TargetRelease.SWEPT_CLEAR
        }
        // 2. Physically there: the final frontier cell is reached at 300 mm.
        val goalPose = Pose2D(target.goalWorld.xM, target.goalWorld.yM, 0.0)
        if (PoseMath.distance(pose, goalPose) <= ExplorePathMath.FINAL_ARRIVAL_M) {
            return TargetRelease.ARRIVED
        }
        // 3. Recheck the current segment and re-plan toward the SAME goal.
        val nextIndex = ExplorePathMath.nextWaypointIndex(target.waypoints, pose)
        if (nextIndex != null) {
            target.wpIndex = nextIndex
            val nextPoint = WorldPoint(target.waypoints[nextIndex].xM, target.waypoints[nextIndex].yM)
            val clear = session.isStraightLineClear(pose, nextPoint)
            if (!clear) {
                val replanned = session.planTo(target.goalWorld, now())
                if (replanned is dev.mibot.core.navigation.planning.PlanResult.Failure) {
                    trace.record("TARGET_REPLAN_FAILED", JSONObject()
                        .put("cellX", target.goalCell.x).put("cellY", target.goalCell.y)
                        .put("code", replanned.code.name))
                    return TargetRelease.UNREACHABLE
                }
                val newPath = session.snapshot().currentPath
                if (newPath.isNullOrEmpty()) return TargetRelease.UNREACHABLE
                target.waypoints = newPath
                target.wpIndex = ExplorePathMath.nextWaypointIndex(newPath, pose) ?: 0
            }
        }
        val currentIndex = ExplorePathMath.nextWaypointIndex(target.waypoints, pose)
        if (currentIndex != null) {
            val remaining = ExplorePathMath.remainingPathM(target.waypoints, currentIndex, pose)
            if (remaining.isFinite() && remaining < target.bestRemainingPathM) {
                target.bestRemainingPathM = remaining
            }
        }
        // 4. No progress: >=2 MOVE steps (or 20 s) without 150 mm of path shrink.
        if (ExplorePathMath.noProgress(target, now())) return TargetRelease.NO_PROGRESS
        // 5. Two consecutive real step failures.
        if (target.consecutiveRealFailures >= MAX_REAL_FAILURES) return TargetRelease.FAILED_TWICE
        return null
    }

    private fun releaseTarget(
        session: NavigationController,
        target: ActiveTarget,
        release: TargetRelease,
    ) {
        val blacklist = release.blacklistsTarget
        if (blacklist) session.blacklistFrontierTarget(target.goalCell, now())
        trace.record("TARGET_RELEASE", JSONObject()
            .put("cellX", target.goalCell.x)
            .put("cellY", target.goalCell.y)
            .put("release", release.name)
            .put("moveStepsTaken", target.moveStepsTaken)
            .put("lockedRemainingPathM", target.lockedRemainingPathM)
            .put("bestRemainingPathM", target.bestRemainingPathM)
            .put("consecutiveRealFailures", target.consecutiveRealFailures)
            .put("blacklisted", blacklist))
        publish(ExplorePhase.RUNNING,
            when (release) {
                TargetRelease.ARRIVED -> "已到达前沿目标，重新选取"
                TargetRelease.SWEPT_CLEAR -> "目标已被激光扫清（前沿格 <4），重新选取"
                TargetRelease.UNREACHABLE -> "目标不可达，已拉黑并重新选取"
                TargetRelease.NO_PROGRESS -> "目标无进展，已拉黑并重新选取"
                TargetRelease.FAILED_TWICE -> "目标连续 2 次真失败，已拉黑并重新选取"
            },
            release.name,
            frontier = null)
    }

    /** B2 terminal semantics: COMPLETE only with real evidence, otherwise a named failure. */
    private fun handleNoTarget(
        frontier: FrontierResult.Complete,
        snapshot: NavigationSnapshot,
        targetsLocked: Int,
    ): Boolean {
        val knownFree = countKnownFree(snapshot.grid)
        val resolution = snapshot.grid.resolutionM
        val knownFreeAreaM2 = knownFree * resolution * resolution
        val accepted = snapshot.frames.sweepsAccepted
        val blocked = frontier.diagnostics?.blacklisted ?: 0
        val reasonName = frontier.reason.name
        val diag = frontier.diagnostics?.compactSummary()
        val detail = if (diag != null) {
            "探索结束：${frontierDescribe(frontier.reason)} [$diag]"
        } else {
            "探索结束：${frontierDescribe(frontier.reason)}"
        }
        val outcome = classifyNoTarget(
            reason = frontier.reason,
            knownFreeAreaM2 = knownFreeAreaM2,
            blacklistedClusters = blocked,
            sweepsAccepted = accepted,
            targetsLocked = targetsLocked,
            minKnownFreeAreaM2 = MIN_COMPLETE_KNOWN_FREE_M2,
        )
        return when (outcome) {
            NoTargetOutcome.COMPLETE -> {
                finish(
                    ExplorePhase.COMPLETE, detail,
                    if (frontier.reason == FrontierReason.COVERAGE_COMPLETE) reasonName else "EXPLORE_COMPLETE",
                    observedFraction = frontier.observedFraction,
                )
                true
            }
            NoTargetOutcome.PARTIAL -> {
                finish(
                    ExplorePhase.PARTIAL,
                    detail + "（$blocked 个前沿被拉黑/不可达，未探明）",
                    "EXPLORE_PARTIAL",
                    observedFraction = frontier.observedFraction,
                )
                true
            }
            NoTargetOutcome.TOO_LITTLE_AREA -> {
                fail(
                    detail + "（已知空闲 %.2f m²，未达 %.1f m²）".format(
                        knownFreeAreaM2, MIN_COMPLETE_KNOWN_FREE_M2),
                    "EXPLORE_TOO_LITTLE_KNOWN_AREA",
                )
                true
            }
            NoTargetOutcome.NO_EVIDENCE -> {
                fail(detail + "（未形成有效探索证据）", "NO_REACHABLE_FRONTIER")
                true
            }
        }
    }

    // ------------------------------------------------------- A2 MOVE-end wait

    /**
     * A2: after a MOVE segment, wait (bounded 5×300 ms ≈ 1500 ms) for
     * `/api/lidar/map/info acceptedSweeps` to advance by at least one.
     *
     * A timeout is recorded (POST_MOVE_SWEEP_TIMEOUT) and never fails the round:
     * when the scan is still fresh the controller continues, and when it is not
     * the normal 3000 ms navigation gate handles staleness.
     */
    private suspend fun awaitPostMoveSweep(baseline: Long?) {
        if (baseline == null) {
            trace.record("POST_MOVE_SWEEP_TIMEOUT", JSONObject()
                .put("detail", "BASELINE_UNKNOWN"))
            return
        }
        val wait = awaitAcceptedSweepAdvance(
            baseline = baseline,
            polls = MOVE_END_POLLS,
            pollMs = MOVE_END_POLL_MS,
            read = { sensors.readLidarMapInfo() },
        )
        if (wait.accepted) {
            trace.record("POST_MOVE_SWEEP_ACCEPTED", JSONObject()
                .put("baseline", baseline)
                .put("now", wait.lastAcceptedSweeps ?: JSONObject.NULL)
                .put("poll", wait.pollsUsed))
        } else {
            trace.record("POST_MOVE_SWEEP_TIMEOUT", JSONObject()
                .put("baseline", baseline)
                .put("lastAcceptedSweeps", wait.lastAcceptedSweeps ?: JSONObject.NULL)
                .put("scanFresh", wait.lastScanFresh ?: JSONObject.NULL))
        }
    }

    /** Remaining heading error after a TURN step; null when it cannot be measured. */
    private fun remainingTurnDeg(
        step: EspFiniteGoal.Step?,
        target: PlannedWaypoint?,
        afterPose: Pose2D?,
    ): Double? {
        if (afterPose == null) return null
        if (target != null) {
            val bearing = PoseMath.angleDelta(
                afterPose.yawRad, atan2(target.yM - afterPose.yM, target.xM - afterPose.xM))
            return Math.toDegrees(bearing)
        }
        return (step as? EspFiniteGoal.Step.Turn)?.let { abs(it.degrees.toDouble()) }
    }

    // ------------------------------------------------ C2 UNKNOWN reconciliation

    /**
     * WP-C2: after a submission whose result is UNKNOWN, never resend blindly.
     *
     * Polls read-only STATUS at most 5 × 300 ms, then confirms "not enqueued"
     * with the goal query. The one sanctioned retry reuses the SAME goalId and
     * is allowed only when the ESP confirms it never entered the queue and the
     * chassis is still. Any STOP evidence (stopCounter jump / e-stop latch) ends
     * the round as STOPPED; a boot change is a hard failure; all polls failing
     * is TRANSPORT_LOST.
     */
    private suspend fun reconcileUnknownSubmission(
        sentGoalId: Int,
        command: String,
        sentBoot: Long?,
        sentStopCounter: Long?,
        poseBefore: Pose2D,
    ): ReconcileVerdict? {
        trace.record("RECONCILING_START", JSONObject()
            .put("goalId", sentGoalId)
            .put("sentBoot", sentBoot ?: JSONObject.NULL)
            .put("sentStopCounter", sentStopCounter ?: JSONObject.NULL))
        publish(ExplorePhase.PAUSED, "有限目标 $sentGoalId 提交结果未知，只读对账中", "RECONCILING")
        var retried = false
        var evidenceSeen = false
        var lastEvidence: ExploreGoalEvidence? = null
        while (currentCoroutineContext().isActive) {
            repeat(ExploreGoalReconciler.MAX_POLLS) { index ->
                val evidence = transport.readGoalStatusEvidence()
                if (evidence != null) {
                    evidenceSeen = true
                    lastEvidence = evidence
                }
                val verdict = evidence?.let {
                    ExploreGoalReconciler.classify(
                        sentBootId = sentBoot,
                        sentStopCounter = sentStopCounter,
                        sentGoalId = sentGoalId,
                        evidence = it,
                        poseStill = PoseMath.distance(
                            poseBefore, activeSession?.snapshot()?.pose ?: poseBefore,
                        ) <= RECONCILE_STILL_TOLERANCE_M,
                        goalFound = null,
                    )
                }
                trace.record("RECONCILING_POLL", JSONObject()
                    .put("goalId", sentGoalId)
                    .put("poll", index + 1)
                    .put("evidence", evidence?.let { e -> JSONObject()
                        .put("bootId", e.bootId ?: JSONObject.NULL)
                        .put("stopCounter", e.stopCounter ?: JSONObject.NULL)
                        .put("activeGoalId", e.activeGoalId ?: JSONObject.NULL)
                        .put("lastFinishedGoalId", e.lastFinishedGoalId ?: JSONObject.NULL)
                        .put("lastStopPath", e.lastStopPath ?: JSONObject.NULL)
                        .put("lastStopOrigin", e.lastStopOrigin ?: JSONObject.NULL)
                        .put("estopLatched", e.estopLatched ?: JSONObject.NULL) }
                        ?: JSONObject.NULL)
                    .put("verdict", verdict?.javaClass?.simpleName ?: "INCONCLUSIVE"))
                if (verdict != null) {
                    trace.record("RECONCILING_RESULT", JSONObject()
                        .put("goalId", sentGoalId)
                        .put("verdict", verdict.javaClass.simpleName))
                    return verdict
                }
                if (index < ExploreGoalReconciler.MAX_POLLS - 1) delay(ExploreGoalReconciler.POLL_INTERVAL_MS)
            }
            // Branch 5: confirm "not enqueued" AND standing still before the one retry.
            val goal = transport.readGoalById(sentGoalId)
            val goalFound = goal?.takeIf { it.has("found") }?.optBoolean("found")
            val still = transport.linkState().holding.not() &&
                PoseMath.distance(poseBefore, activeSession?.snapshot()?.pose ?: poseBefore) <=
                RECONCILE_STILL_TOLERANCE_M
            val retryVerdict = ExploreGoalReconciler.classify(
                sentBootId = sentBoot,
                sentStopCounter = sentStopCounter,
                sentGoalId = sentGoalId,
                evidence = lastEvidence ?: ExploreGoalEvidence(),
                poseStill = still,
                goalFound = goalFound,
            )
            when {
                retryVerdict == ReconcileVerdict.NotEnqueued && !retried -> {
                    retried = true
                    trace.record("RECONCILING_RETRY", JSONObject().put("goalId", sentGoalId))
                    val retry = transport.sendGoalOnce(sentGoalId, command)
                    when (retry.state) {
                        EspTaskSubmissionState.ACCEPTED -> {
                            trace.record("RECONCILING_RESULT", JSONObject()
                                .put("goalId", sentGoalId).put("verdict", "RETRY_ACCEPTED"))
                            return ReconcileVerdict.Active
                        }
                        EspTaskSubmissionState.UNKNOWN -> Unit // poll again
                        EspTaskSubmissionState.REJECTED -> return ExploreGoalReconciler.unconfirmed(
                            "同 goalId 重试被拒绝：${retry.reason}")
                    }
                }
                retryVerdict == ReconcileVerdict.NotEnqueued && retried ->
                    return ExploreGoalReconciler.unconfirmed(
                        "同 goalId 重试后仍未入队")
                retryVerdict != null -> return retryVerdict
                !evidenceSeen ->
                    return ExploreGoalReconciler.exhausted(
                        "5×${ExploreGoalReconciler.POLL_INTERVAL_MS}ms 内未取得可读 STATUS")
                else ->
                    return ExploreGoalReconciler.exhausted("对账轮询超时，目标状态仍未查明")
            }
        }
        return null
    }

    // --------------------------------------------------------------- helpers

    private fun countKnownFree(grid: GridSnapshot): Int {
        val cells = grid.copyCells()
        var count = 0
        for (value in cells) if (value.toInt() == OccupancyGrid.FREE_BYTE) count++
        return count
    }

    private fun describeStep(step: EspFiniteGoal.Step): String = when (step) {
        is EspFiniteGoal.Step.Move -> "前进 ${step.millimetres}mm（PWM ${step.pwm}）"
        is EspFiniteGoal.Step.Turn -> "转向 ${step.degrees}°"
        is EspFiniteGoal.Step.Arc -> "弧线 R${step.radiusMm} ${step.degrees}°"
    }

    private fun frontierDescribe(reason: FrontierReason): String = when (reason) {
        FrontierReason.COVERAGE_COMPLETE -> "已知区域覆盖率已达标"
        FrontierReason.NO_FRONTIER_CELLS -> "没有可用前沿格"
        FrontierReason.ALL_CLUSTERS_EXCLUDED -> "所有前沿簇都被排除"
        FrontierReason.NONE_REACHABLE -> "没有可到达的前沿"
        FrontierReason.FOUND -> "已选中前沿"
        FrontierReason.INVALID_POSE -> "位姿无效"
    }

    private fun linkRefusal(link: ExploreLinkState): String? = when {
        !link.connected -> "ESP 未连接"
        link.fault -> "ESP 故障"
        link.holding -> "手动按住中"
        link.foreignOwner -> "其他控制端占用"
        link.identityConflict -> "ESP 启动标识冲突"
        !link.stopped -> "STOP 尚未由 ESP 确认"
        !link.ready -> "有限目标链路未就绪"
        else -> null
    }

    private fun detailCode(link: ExploreLinkState): String = when {
        !link.connected -> "LINK_DOWN"
        link.fault -> "ESP_FAULT"
        link.holding -> "ESP_HOLDING"
        link.foreignOwner -> "FOREIGN_OWNER"
        link.identityConflict -> "IDENTITY_CONFLICT"
        !link.stopped -> "STOP_NOT_ACKNOWLEDGED"
        !link.ready -> "TASK_LINK_NOT_READY"
        else -> "UNKNOWN"
    }

    private fun fail(detail: String, reason: String): Boolean {
        mutable.value = mutable.value.copy(
            phase = ExplorePhase.FAILED,
            detail = detail,
            reason = reason,
            frontierX = null,
            frontierY = null,
        )
        publishLiveMapForced()
        endTraceRound()
        return false
    }

    private fun finish(
        phase: ExplorePhase,
        detail: String,
        reason: String,
        observedFraction: Double? = mutable.value.observedFraction,
    ) {
        mutable.value = mutable.value.copy(
            phase = phase,
            detail = detail,
            reason = reason,
            observedFraction = observedFraction,
            frontierX = null,
            frontierY = null,
        )
        publishLiveMapForced()
        endTraceRound()
    }

    private fun publish(
        phase: ExplorePhase,
        detail: String,
        reason: String,
        observedFraction: Double? = mutable.value.observedFraction,
        frontier: WorldPoint? = null,
    ) {
        mutable.value = mutable.value.copy(
            phase = phase,
            detail = detail,
            reason = reason,
            observedFraction = observedFraction,
            frontierX = frontier?.xM,
            frontierY = frontier?.yM,
        )
    }

    /**
     * Pushes the round's live grid to the UI at most once per [LIVE_MAP_MIN_INTERVAL_MS],
     * and only when the facade revision actually changed (unless [force]).
     */
    private fun publishLiveMap(
        snapshot: NavigationSnapshot,
        frontier: WorldPoint?,
        force: Boolean = false,
    ) {
        val revision = snapshot.revision
        val at = now()
        if (!force && (revision == liveMapRevision ||
                (liveMapAtMs != Long.MIN_VALUE && at - liveMapAtMs < LIVE_MAP_MIN_INTERVAL_MS))
        ) {
            return
        }
        liveMapRevision = revision
        liveMapAtMs = at
        liveMapMutable.value = ExploreLiveMapFrame(
            revision = revision,
            grid = snapshot.grid,
            pose = snapshot.pose,
            path = snapshot.currentPath.orEmpty(),
            frontier = frontier,
            fusedDistanceM = snapshot.fusedDistanceM,
            fusedLinearMps = snapshot.fusedLinearMps,
            fusedAngularRadPs = snapshot.fusedAngularRadPs,
            fusedTrail = snapshot.fusedTrail,
        )
    }

    /** Exposes the active/most-recent 5 cm [NavigationController] for manual map saving. */
    fun latestController(): NavigationController? = activeSession

    /** Last map frame before a terminal state; never throttled or skipped. */
    private fun publishLiveMapForced() {
        val session = activeSession ?: return
        publishLiveMap(session.snapshot(), null, force = true)
        val st = mutable.value
        if (st.phase == ExplorePhase.COMPLETE || st.phase == ExplorePhase.PARTIAL) {
            runCatching { onRoundMapReady?.invoke(session, st) }
        }
    }

    private fun endTraceRound() {
        if (!traceRoundActive) return
        traceRoundActive = false
        val status = mutable.value
        trace.endRound(JSONObject()
            .put("phase", status.phase.name)
            .put("reason", status.reason)
            .put("detail", status.detail)
            .put("goalsSent", status.goalsSent)
            .put("observedFraction", status.observedFraction ?: JSONObject.NULL))
    }

    private fun poseJson(pose: Pose2D?): JSONObject? =
        if (pose == null || !pose.isFinite) null else JSONObject()
            .put("x", pose.xM)
            .put("y", pose.yM)
            .put("yawDeg", Math.toDegrees(pose.yawRad))

    private companion object {
        val TERMINAL = setOf(ExplorePhase.COMPLETE, ExplorePhase.PARTIAL, ExplorePhase.FAILED,
            ExplorePhase.STOPPED)

        /** B2: two consecutive real (non-TURN_SHORT-within-15°) failures blacklist the target. */
        const val MAX_REAL_FAILURES = 2

        /**
         * Minimum mapped free area before "no frontier" may be called completion.
         *
         * The previous threshold was 20 cells, which at 5 cm is 0.05 m² — about the
         * footprint of the robot itself, so any momentary loss of frontier reported
         * completion. 1.5 m² is a floor for a single real room and is **pending
         * calibration** against the actual rooms this robot runs in.
         */
        const val MIN_COMPLETE_KNOWN_FREE_M2 = 1.5

        /** A2 MOVE-end wait: 5 polls × 300 ms ≈ 1500 ms. */
        const val MOVE_END_POLLS = 5
        const val MOVE_END_POLL_MS = 300L

        /** C2 "chassis still" tolerance for the single same-goal retry. */
        const val RECONCILE_STILL_TOLERANCE_M = 0.02

        /** UI refresh floor for the live grid; the facade revision changes far more often. */
        const val LIVE_MAP_MIN_INTERVAL_MS = 250L
    }
}

/**
 * Converts the firmware's own fused local `/api/odom` pose into the cumulative
 * four-wheel count shape `DeadReckoningOdometry` accepts.
 *
 * This is an adapter, not a second estimator: the firmware pose remains the
 * source of position and yaw; only the input grammar is reconstructed. The
 * coordinator itself no longer uses it (it feeds the firmware pose through
 * `NavigationController.onExternalPose`); it is kept because the count grammar
 * is still unit-tested independently.
 */
internal class PoseToCounts(
    private val countsPerMeter: Double,
    private val trackWidthM: Double,
) {
    private var lastPose: Pose2D? = null
    private var lastBoot: Long? = null
    private var lastOrigin: Long? = null
    private var leftM = 0.0
    private var rightM = 0.0

    fun reset(sample: ExploreOdom?) {
        lastPose = sample?.pose
        lastBoot = sample?.boot
        lastOrigin = sample?.originId
        leftM = 0.0
        rightM = 0.0
    }

    /**
     * Forget the previous pose without rewinding the cumulative counts. Used
     * when the ESP restarts: the next sample baselines with zero delta instead
     * of pretending the counter jump was travel.
     */
    fun rebase() {
        lastPose = null
    }

    fun next(sample: ExploreOdom): IntArray {
        val epochChanged = (lastBoot != null && sample.boot != null && lastBoot != sample.boot) ||
            (lastOrigin != null && sample.originId != null && lastOrigin != sample.originId)
        val previous = lastPose
        if (previous == null || epochChanged) {
            // Rebase without inventing motion across a reset.
            lastPose = sample.pose
            lastBoot = sample.boot ?: lastBoot
            lastOrigin = sample.originId ?: lastOrigin
            return counts()
        }
        val dYaw = PoseMath.angleDelta(previous.yawRad, sample.pose.yawRad)
        // Signed projection on the mid-step heading: forward travel is positive, a reverse
        // arc contributes negative arc length instead of pretending it was forward.
        val midYaw = previous.yawRad + dYaw / 2.0
        val distance = (sample.pose.xM - previous.xM) * cos(midYaw) +
            (sample.pose.yM - previous.yM) * sin(midYaw)
        if (!distance.isFinite() || abs(distance) > MAX_REBASE_STEP_M || !dYaw.isFinite()) {
            lastPose = sample.pose
            lastBoot = sample.boot ?: lastBoot
            lastOrigin = sample.originId ?: lastOrigin
            return counts()
        }
        leftM += distance - dYaw * trackWidthM / 2.0
        rightM += distance + dYaw * trackWidthM / 2.0
        lastPose = sample.pose
        lastBoot = sample.boot ?: lastBoot
        lastOrigin = sample.originId ?: lastOrigin
        return counts()
    }

    private fun counts(): IntArray {
        val left = (leftM * countsPerMeter).roundToInt()
        val right = (rightM * countsPerMeter).roundToInt()
        return intArrayOf(left, left, right, right)
    }

    private companion object {
        /** A single >1 m pose jump is treated as an origin/fault rebase, not travel. */
        const val MAX_REBASE_STEP_M = 1.0
    }
}
