package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.facade.NavigationConfig
import dev.mibot.core.navigation.facade.NavigationController
import dev.mibot.core.navigation.facade.NavigationStatus
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.core.navigation.planning.ContactObstacleOverlay
import dev.mibot.core.navigation.planning.GotoRoute
import dev.mibot.core.navigation.planning.GotoRoutePlanner
import dev.mibot.core.navigation.planning.InferredContact
import dev.mibot.core.navigation.planning.MotionContactDetector
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlannedWaypoint
import dev.mibot.core.navigation.planning.SmoothTrajectoryOptions
import dev.mibot.core.navigation.planning.SmoothTrajectoryPlanner
import dev.mibot.core.navigation.planning.WorldPoint
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.esp.StopCallerTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.math.abs
import kotlin.math.atan2

/** Operator-facing phase of one fixed-goal ("goto") execution. */
internal enum class GotoPhase { IDLE, RUNNING, ARRIVED, FAILED, STOPPED }

internal val GotoPhase.isTerminal: Boolean
    get() = this == GotoPhase.ARRIVED || this == GotoPhase.FAILED || this == GotoPhase.STOPPED

/**
 * One fixed-goal chain, exposed to the UI as a StateFlow.
 *
 * [goalX]/[goalY] are the *requested* target, [distanceToGoalM] the latest
 * firmware-pose distance. [reason] is the concrete machine token (ARRIVED,
 * GOAL_UNKNOWN, NO_PATH, ESP_STOP, ...), never a generic "失败".
 */
internal data class GotoStatus(
    val phase: GotoPhase = GotoPhase.IDLE,
    val detail: String = "",
    val reason: String = "",
    val goalX: Double? = null,
    val goalY: Double? = null,
    val goalsSent: Int = 0,
    val distanceToGoalM: Double? = null,
    val lastGoalResult: String = "",
)

/**
 * One requested destination.
 *
 * [rememberedStandingPose] is true only for the App's remembered home pose, which
 * gets the same standing-cell exemptions as `ReturnHomePlanner`. [boot]/[originId]
 * are the odometry epoch the pose was recorded in; a mismatch refuses the run
 * instead of driving to a coordinate in a different frame.
 */
internal data class GotoTarget(
    val xM: Double,
    val yM: Double,
    val label: String = "目标",
    val rememberedStandingPose: Boolean = false,
    val boot: Long? = null,
    val originId: Long? = null,
    /** True when the target lives in a relocalized saved map frame (valid across ESP reboots). */
    val relocalizedInSavedMap: Boolean = false,
    /** Optional PWM speed override (40..180): e.g. 55 slow roam, 90 normal, 135 fast. */
    val pwmOverride: Int? = null,
)

/**
 * App-side executor for "go to the selected point" / "go home".
 *
 * It reuses the exploration round's execution machinery instead of adding a
 * second motion dialect:
 * - `/api/odom` + `/api/lidar` feed the same `NavigationController` mapper;
 * - [GotoRoutePlanner] reuses `GlobalPathPlanner` (0.20 m HARD inflation) and its
 *   LOS string-pulling to produce the waypoint list;
 * - [ExploreGoalSteps] turns each waypoint into one TURN (<= 90°) or MOVE
 *   (<= 800 mm) primitive;
 * - [ExplorePathMath] decides waypoint/arrival/no-progress geometry;
 * - [ExploreTransport.sendGoalOnce] + [ExploreTransport.readGoalById] +
 *   [ExploreGoalReconciler] dispatch and reconcile, never blind-resend;
 * - a MOVE step waits for the ESP's acceptedSweeps to advance.
 *
 * STOP semantics are the explore round's: operator cancel, authority-epoch
 * change and a real ESP stopCounter advance all end the chain; a link drop only
 * pauses dispatch. The firmware's own STOP/watchdog/goal deadline remain the
 * physical authority.
 */
internal class GotoCoordinator(
    private val scope: CoroutineScope,
    private val sensors: ExploreSensorSource,
    private val transport: ExploreTransport,
    private val now: () -> Long,
    private val preflight: () -> String?,
    private val stopConfirmed: () -> Boolean,
    private val authorityToken: () -> Long,
    private val config: NavigationConfig = NavigationConfig(
        planOptions = PlanOptions(robotRadiusM = GotoRoutePlanner.ROBOT_RADIUS_M),
    ),
    // Ruling #547 Q5: the FM1828 completes about one revolution per 200 ms (measured,
    // 148 revolutions in 30 s), so polling faster than that re-reads the same sweep and
    // spends one of the ESP's 7 lwIP sockets on a reply the coordinator already has.
    // 150 ms here was the same mistake ExploreCoordinator fixed in 46a71005.
    private val sensorPollMs: Long = 200L,
    private val goalPollMs: Long = 250L,
    private val linkRetryMs: Long = 500L,
    private val maxGoals: Int = 200,
    private val maxMoveMm: Int = ExploreGoalSteps.MAX_MOVE_MM_UNCALIBRATED,
    private val maxSingleTurnDeg: Int = ExploreGoalSteps.DEFAULT_MAX_SINGLE_TURN_DEG,
    private val geometryCalibrated: Boolean = false,
    private val pwm: Int = 90,
    private val goalTimeoutMs: Long = 25_000L,
    private val firstPoseTimeoutMs: Long = 10_000L,
    private val firstSweepTimeoutMs: Long = 15_000L,
    /** Terminal status callback, used by the ViewModel to surface the reason in `_navNotice`. */
    private val notifyTerminal: (GotoStatus) -> Unit = {},
    /** Optional pre-built 5 cm map (from finished exploration or relocalized saved map). */
    private val initialController: () -> NavigationController? = { null },
    /** Optional temporary visual low-obstacle overlay (does not mutate saved radar map). */
    private val visualObstacleOverlay: ((dev.mibot.core.navigation.mapping.OccupancyGrid) -> dev.mibot.core.navigation.mapping.OccupancyGrid)? = null,
    /** Optional sink to mirror motion-inferred contact obstacles onto the shared visual obstacle map. */
    private val onContactObstacleDetected: ((InferredContact) -> Unit)? = null,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val mutable = MutableStateFlow(GotoStatus())
    val status: StateFlow<GotoStatus> = mutable.asStateFlow()

    private var job: Job? = null
    @Volatile private var activeSession: NavigationController? = null
    @Volatile private var stopRequested = false
    @Volatile private var terminalNotified = false

    private var authorizedToken = 0L
    private var authorizedBoot: Long? = null
    private var authorizedStopCounter: Long? = null

    /** Returns false only when the run was refused before any motion could start. */
    fun start(settledStopCounter: Long?, requested: GotoTarget): Boolean = synchronized(lock) {
        if (job?.isActive == true) return@synchronized false
        preflight()?.let { return@synchronized fail(it, "PREFLIGHT_REFUSED") }
        val link = transport.linkState()
        linkRefusal(link)?.let { return@synchronized fail(it, detailCode(link)) }
        if (!stopConfirmed()) {
            return@synchronized fail("STOP 尚未确认；请先确认 ESP 已停止", "STOP_NOT_CONFIRMED")
        }
        if (settledStopCounter == null) {
            return@synchronized fail("STOP 计数未在握手后落账，拒绝启动", "STOP_COUNTER_NOT_SETTLED")
        }
        if (!requested.xM.isFinite() || !requested.yM.isFinite()) {
            return@synchronized fail("目标坐标不是有限数", "INVALID_GOAL")
        }
        authorizedToken = authorityToken()
        authorizedBoot = link.boot
        authorizedStopCounter = settledStopCounter
        stopRequested = false
        terminalNotified = false
        mutable.value = GotoStatus(
            phase = GotoPhase.RUNNING,
            detail = "启动中：${requested.label} (%.2f, %.2f) m".format(requested.xM, requested.yM),
            reason = "STARTED",
            goalX = requested.xM,
            goalY = requested.yM,
        )
        job = scope.launch(Dispatchers.Default) { runLoop(requested) }
        true
    }

    fun isActive(): Boolean = synchronized(lock) { job?.isActive == true }

    /** Stop before a manual gesture; never send a stale goto goal afterwards. */
    fun cancelForManualTakeover(): Boolean {
        if (!isActive()) return false
        stop()
        return true
    }

    fun stop() {
        if (!isActive()) return
        stopRequested = true
        job?.cancel()
        transport.stop(StopCallerTag.EXPLORE_CANCEL, explicitGlobalStop = true)
        setTerminal(GotoPhase.STOPPED, "人工停止", "OPERATOR_STOP")
    }

    fun close() = stop()

    // ------------------------------------------------------------------ loop

    private suspend fun runLoop(requested: GotoTarget) {
        var controller: NavigationController? = null
        var pendingId = 0
        var pendingSince = 0L
        var pendingTimeoutMs = goalTimeoutMs
        var pendingStep: EspFiniteGoal.Step? = null
        var pendingSteps: List<EspFiniteGoal.Step> = emptyList()
        var pendingPoseBefore: Pose2D? = null
        var pendingTarget: PlannedWaypoint? = null
        var pendingSweepBaseline: Long? = null
        var goalLive = false
        var goalsSent = 0
        var route: List<PlannedWaypoint>? = null
        var routeIndex = 0
        var effectiveGoalX = requested.xM
        var effectiveGoalY = requested.yM
        var snappedToNearest = false
        val activePwm = (requested.pwmOverride ?: pwm).coerceIn(40, 180)
        val contactOverlay = ContactObstacleOverlay()
        var consecutiveContactDetours = 0
        var queuedDetourStep: EspFiniteGoal.Step? = null
        var firstSweepAt = now()
        var runBoot: Long? = null
        var runOrigin: Long? = null

        try {
            when (val started = sensors.ensureLidarStarted()) {
                is ExploreLidarStart.Started -> publish(
                    "激光会话已启动（${started.code}）", started.code)
                is ExploreLidarStart.Failed -> {
                    fail(
                        "激光会话启动失败：${started.code}${if (started.detail.isBlank()) "" else " · ${started.detail}"}",
                        started.code,
                    )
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
                    runBoot = odom.boot
                    runOrigin = odom.originId
                    epochRefusal(requested, odom)?.let { (detail, reason) ->
                        fail(detail, reason)
                        return
                    }
                    controller = initialController() ?: NavigationController(
                        config.copy(
                            odometry = config.odometry.copy(initialPose = odom.pose),
                            // Home is the explicit App record; this transient mapper
                            // must not overwrite it with its own first pose.
                            recordHomeOnFirstPose = false,
                        ),
                    )
                    // The firmware pose is the only position input.
                    controller.onExternalPose(odom.pose, odom.sampledAtMs, resetClock = true)
                    publish("已取得 ESP 里程计位姿，等待激光扫掠", "POSE_READY")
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
                if (authorityToken() != authorizedToken) {
                    finish(GotoPhase.STOPPED, "STOP 已触发，本次执行结束", "MOTION_EPOCH_CHANGED")
                    return
                }
                val link = transport.linkState()
                if (!link.connected) {
                    publish("控制链路断开，暂停下发；恢复后继续", "LINK_LOST")
                    delay(linkRetryMs)
                    continue
                }
                if (link.boot != null && authorizedBoot != null && link.boot != authorizedBoot) {
                    // A reboot creates a new odometry/map epoch: the requested
                    // coordinate belongs to the old frame, so this is not a pause.
                    if (pendingId > 0) transport.completeGoal(pendingId)
                    fail("ESP 已重启（boot $authorizedBoot → ${link.boot}），目标坐标属于旧地图纪元", "ESP_REBOOT")
                    return
                }
                val currentCounter = link.stopCounter
                val baselineCounter = authorizedStopCounter
                if (link.boot != null && authorizedBoot != null &&
                    currentCounter != null && baselineCounter != null &&
                    currentCounter > baselineCounter
                ) {
                    finish(GotoPhase.STOPPED, "ESP STOP 计数变化，本次执行结束", "ESP_STOP")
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
                    publish(linkProblem, detailCode(link))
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
                    publish("STOP 尚未确认，暂停下发", "STOP_NOT_CONFIRMED")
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
                    publish(refusal, "PREFLIGHT_REFUSED")
                    delay(linkRetryMs)
                    continue
                }

                // Sensors: sweep first, pose immediately after, same cadence as the
                // exploration round so the mapper's pose-to-sweep skew stays small.
                val document = sensors.readLidarDocument()
                val odom = sensors.readOdom()
                if (odom != null) {
                    epochRefusal(requested, odom)?.let { (detail, reason) ->
                        fail(detail, reason)
                        return
                    }
                    if ((runBoot != null && odom.boot != null && odom.boot != runBoot) ||
                        (runOrigin != null && odom.originId != null && odom.originId != runOrigin)
                    ) {
                        fail("ESP 里程计纪元变化（boot/origin），目标坐标已失效", "ODOM_ORIGIN_CHANGED")
                        return
                    }
                    session.onExternalPose(odom.pose, odom.sampledAtMs)
                }
                if (document != null) {
                    session.onLidarApi(document, now())
                } else if (now() - firstSweepAt > firstSweepTimeoutMs) {
                    fail("${firstSweepTimeoutMs}ms 内没有可读的 /api/lidar 文档", "LIDAR_TIMEOUT")
                    return
                }
                val preTick = session.snapshot()
                if (preTick.frames.sweepsAccepted == 0L &&
                    now() - firstSweepAt > firstSweepTimeoutMs
                ) {
                    fail("激光帧未被建图门限接受（sweeps=0，可能无有效回波）", "LIDAR_NO_VALID_SWEEP")
                    return
                }
                val ticked = if (preTick.poseAtMs != null) session.tick(now()) else preTick
                if (ticked.status == NavigationStatus.STUCK) {
                    fail("路径持续受阻（STUCK），本次执行结束", "STUCK")
                    return
                }
                val pose = ticked.pose
                if (pose != null) {
                    val distance = PoseMath.distance(pose, Pose2D(requested.xM, requested.yM, 0.0))
                    updateStatus { current ->
                        current.copy(distanceToGoalM = if (distance.isFinite()) distance else null)
                    }
                }

                if (pendingId > 0) {
                    if (now() - pendingSince > pendingTimeoutMs) {
                        transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                        goalLive = false
                        fail("有限目标 $pendingId 结果超时，已 STOP", "GOAL_TIMEOUT")
                        return
                    }
                    val response = transport.readGoalById(pendingId)
                    if (response != null && response.optBoolean("found", false) &&
                        response.optString("state") == "FINISHED"
                    ) {
                        transport.completeGoal(pendingId)
                        val finishedId = pendingId
                        val plannedStep = pendingStep
                        val plannedSteps = pendingSteps
                        val plannedTarget = pendingTarget
                        val wasMove = plannedSteps.any {
                            it is EspFiniteGoal.Step.Move || it is EspFiniteGoal.Step.Arc
                        }
                        val success = response.optBoolean("success", false)
                        val reason = response.optString("reason", "UNKNOWN")
                        updateStatus { it.copy(lastGoalResult = response.toString()) }
                        pendingId = 0
                        pendingSteps = emptyList()
                        goalLive = false
                        // Judge the step on the firmware's post-step pose.
                        // Same defect as ExploreCoordinator had: reading `afterOdom.pose`
                        // (raw firmware pose) while `poseBefore` comes from
                        // `snapshot().pose` (map<-odom corrected) put two frames inside one
                        // progress judgement. Always judge on the corrected pose.
                        val afterOdom = sensors.readOdom()
                        if (afterOdom != null) {
                            session.onExternalPose(afterOdom.pose, afterOdom.sampledAtMs)
                        }
                        val afterPose = session.snapshot().pose
                        if (wasMove) awaitPostMoveSweep(pendingSweepBaseline)

                        val headingRemainderDeg = remainingTurnDeg(plannedStep, plannedTarget, afterPose)
                        val accepted = success || (reason == "TURN_SHORT" &&
                            headingRemainderDeg != null &&
                            abs(headingRemainderDeg) <= ExploreGoalSteps.DEFAULT_ALIGN_TOLERANCE_DEG)
                        var arrived = false
                        if (afterPose != null) {
                            val distance = PoseMath.distance(
                                afterPose, Pose2D(requested.xM, requested.yM, 0.0))
                            updateStatus { it.copy(distanceToGoalM = distance) }
                            if (distance <= GOTO_FINAL_ARRIVAL_M) {
                                finish(
                                    GotoPhase.ARRIVED,
                                    "已到达${requested.label}：距目标 %.0f mm，共下发 ${goalsSent} 个有限目标"
                                        .format(distance * 1000.0),
                                    "ARRIVED",
                                )
                                arrived = true
                            }
                        }
                        if (arrived) return
                        val latestOccupancy = GotoRoutePlanner.occupancyOf(session.snapshot().grid)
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
                        if (inferredContact != null && consecutiveContactDetours < MAX_CONTACT_DETOURS) {
                            consecutiveContactDetours++
                            contactOverlay.record(inferredContact, now())
                            onContactObstacleDetected?.invoke(inferredContact)
                            route = null
                            routeIndex = 0
                            queuedDetourStep = afterPose?.let {
                                MotionContactDetector.planDetourBackoffStep(
                                    grid = latestOccupancy,
                                    pose = it,
                                    side = inferredContact.side,
                                )
                            }
                            publish(
                                "疑似顶到未探出低障（${inferredContact.side.label}，${inferredContact.reason}），已标记虚拟障碍并尝试绕行（第 ${consecutiveContactDetours} 次）",
                                "CONTACT_DETOUR",
                            )
                            delay(sensorPollMs)
                            continue
                        }
                        if (!accepted) {
                            // A real FAILED / STOPPED step is a terminal failure for a
                            // fixed goal: stop the chain and report the firmware reason.
                            // The only non-success accepted above is TURN_SHORT within 15°.
                            transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                            goalLive = false
                            fail(
                                "有限目标 $finishedId 执行失败（$reason），已 STOP",
                                "GOAL_FAILED",
                            )
                            return
                        }
                        if (wasMove) consecutiveContactDetours = 0
                        delay(sensorPollMs)
                        continue
                    }
                    delay(goalPollMs)
                    continue
                }

                if (pose == null) {
                    publish("等待有效位姿", "POSE_STALE")
                    delay(sensorPollMs)
                    continue
                }
                if (ticked.frames.sweepsAccepted == 0L) {
                    delay(sensorPollMs)
                    continue
                }

                var goalPose = Pose2D(effectiveGoalX, effectiveGoalY, 0.0)
                // Arrival is a physical fact; it ends the chain before any step.
                if (PoseMath.distance(pose, goalPose) <= GOTO_FINAL_ARRIVAL_M) {
                    val arrivedMsg = if (snappedToNearest) {
                        "已到达${requested.label}最近可达点 (%.2f, %.2f)：距该点 %.0f mm"
                            .format(effectiveGoalX, effectiveGoalY, PoseMath.distance(pose, goalPose) * 1000.0)
                    } else {
                        "已到达${requested.label}：距目标 %.0f mm（未再下发新目标）"
                            .format(PoseMath.distance(pose, goalPose) * 1000.0)
                    }
                    finish(GotoPhase.ARRIVED, arrivedMsg, "ARRIVED")
                    return
                }

                val snapshot = session.snapshot()
                val baseOccupancy = GotoRoutePlanner.occupancyOf(snapshot.grid)
                val withVisual = visualObstacleOverlay?.invoke(baseOccupancy) ?: baseOccupancy
                val occupancy = contactOverlay.overlayOnto(withVisual, now(), robotPose = pose)
                val plannerOptions = GotoRoutePlanner.Options(
                    robotRadiusM = config.planOptions.robotRadiusM,
                    rememberedStandingPose = requested.rememberedStandingPose,
                    snapUnreachableGoal = true,
                )
                var path = route
                var nextIndex = path?.let {
                    ExplorePathMath.nextWaypointIndexFrom(it, routeIndex, pose)
                }
                val nextPoint = nextIndex?.let { path?.getOrNull(it) }
                val segmentStale = path != null && nextIndex != null && nextPoint != null &&
                    !GotoRoutePlanner.isSegmentClear(
                        occupancy, pose, WorldPoint(nextPoint.xM, nextPoint.yM), plannerOptions)
                if (path == null || nextIndex == null || segmentStale) {
                    when (val planned = GotoRoutePlanner.plan(
                        occupancy, pose, WorldPoint(requested.xM, requested.yM), plannerOptions,
                    )) {
                        is GotoRoute.Rejected -> {
                            fail(
                                planned.detail +
                                    if (goalsSent > 0) "（已执行 $goalsSent 个有限目标后重规划失败）" else "",
                                planned.reason.name,
                            )
                            return
                        }
                        is GotoRoute.Ready -> {
                            val snapped = planned.snappedGoal
                            if (snapped != null) {
                                effectiveGoalX = snapped.xM
                                effectiveGoalY = snapped.yM
                                snappedToNearest = true
                                goalPose = Pose2D(effectiveGoalX, effectiveGoalY, 0.0)
                                if (PoseMath.distance(pose, goalPose) <= GOTO_FINAL_ARRIVAL_M) {
                                    finish(
                                        GotoPhase.ARRIVED,
                                        "目标不可达，当前已在${requested.label}最近可达点 (%.2f, %.2f)"
                                            .format(effectiveGoalX, effectiveGoalY),
                                        "ARRIVED",
                                    )
                                    return
                                }
                            } else {
                                effectiveGoalX = requested.xM
                                effectiveGoalY = requested.yM
                                snappedToNearest = false
                                goalPose = Pose2D(effectiveGoalX, effectiveGoalY, 0.0)
                            }
                            path = planned.waypoints
                            route = path
                            routeIndex = ExplorePathMath.nextWaypointIndexFrom(path, 0, pose) ?: 0
                            nextIndex = ExplorePathMath.nextWaypointIndexFrom(path, routeIndex, pose)
                            publish(
                                if (snapped != null) {
                                    "目标不可达，已自动贴近至最近可达点 (%.2f, %.2f)，规划 %d 个航点 / %.2f m"
                                        .format(effectiveGoalX, effectiveGoalY, path.size, planned.pathLengthM)
                                } else {
                                    "已规划 ${path.size} 个航点 / %.2f m，目标 %.0f mm"
                                        .format(planned.pathLengthM,
                                            PoseMath.distance(pose, goalPose) * 1000.0)
                                },
                                "ROUTE_READY",
                            )
                        }
                    }
                }
                if (nextIndex != null) routeIndex = nextIndex
                val waypoint = path?.getOrNull(nextIndex ?: -1)
                if (waypoint == null) {
                    val distance = PoseMath.distance(pose, goalPose)
                    if (distance <= GOTO_FINAL_ARRIVAL_M) {
                        val arrivedMsg = if (snappedToNearest) {
                            "已到达${requested.label}最近可达点 (%.2f, %.2f)".format(effectiveGoalX, effectiveGoalY)
                        } else {
                            "已到达${requested.label}"
                        }
                        finish(GotoPhase.ARRIVED, arrivedMsg, "ARRIVED")
                    } else {
                        // Within 30 cm but outside 12 cm: perform one direct precision approach step.
                        val finalSteps = ExploreGoalSteps.plan(
                            pose = pose,
                            targetX = effectiveGoalX,
                            targetY = effectiveGoalY,
                            maxMoveMm = maxMoveMm,
                            pwm = activePwm,
                            alignToleranceDeg = 6.0,
                            maxSingleTurnDeg = maxSingleTurnDeg,
                            geometryCalibrated = geometryCalibrated,
                        )
                        if (finalSteps.isEmpty()) {
                            finish(GotoPhase.ARRIVED, "已到达${requested.label}", "ARRIVED")
                            return
                        }
                        route = listOf(PlannedWaypoint(effectiveGoalX, effectiveGoalY, 0, 0))
                        routeIndex = 0
                        delay(sensorPollMs)
                        continue
                    }
                    return
                }
                val detourNow = queuedDetourStep
                val steps = if (detourNow != null) {
                    queuedDetourStep = null
                    listOf(detourNow)
                } else {
                    val smoothPlan = if (path != null && nextIndex != null) {
                        SmoothTrajectoryPlanner.plan(
                            grid = occupancy,
                            pose = pose,
                            waypoints = path,
                            startIndex = nextIndex,
                            options = SmoothTrajectoryOptions(
                                robotRadiusM = config.planOptions.robotRadiusM,
                                pwm = activePwm,
                                maxMoveMm = ExploreGoalSteps.maxMoveMmFor(geometryCalibrated).coerceAtMost(maxMoveMm),
                                maxSegments = 6,
                                maxHorizonM = 2.4,
                                maxSingleTurnDeg = maxSingleTurnDeg,
                                rememberedStandingPose = requested.rememberedStandingPose,
                            ),
                        )
                    } else null
                    smoothPlan?.steps ?: ExploreGoalSteps.plan(
                        pose = pose,
                        targetX = waypoint.xM,
                        targetY = waypoint.yM,
                        maxMoveMm = maxMoveMm,
                        pwm = activePwm,
                        alignToleranceDeg = 6.0,
                        maxSingleTurnDeg = maxSingleTurnDeg,
                        geometryCalibrated = geometryCalibrated,
                    )
                }
                if (steps.isEmpty()) {
                    // At the 10 mm floor: treat the waypoint as reached and re-plan.
                    route = null
                    routeIndex = 0
                    delay(sensorPollMs)
                    continue
                }
                if (goalsSent >= maxGoals) {
                    fail("本次已下发 $maxGoals 个有限目标，停止以免无限循环", "GOAL_LIMIT")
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
                pendingSweepBaseline = if (hasRollingStep) {
                    sensors.readLidarMapInfo()?.acceptedSweeps
                } else null
                val submission = try {
                    transport.sendGoalOnce(id, command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The exception may have happened after the ESP accepted the
                    // command; send a tagged STOP rather than leaving that ambiguous.
                    transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                    fail("提交有限目标异常：${e.javaClass.simpleName}，禁止自动重发", "GOAL_SUBMIT_ERROR")
                    return
                }
                when (submission.state) {
                    EspTaskSubmissionState.ACCEPTED -> Unit
                    EspTaskSubmissionState.UNKNOWN -> {
                        // WP-C2: no blind resend. Read-only reconcile first.
                        when (val verdict = reconcileUnknownSubmission(
                            sentGoalId = id,
                            command = command,
                            sentBoot = link.firmwareBootId,
                            sentStopCounter = link.stopCounter,
                            poseBefore = pose,
                        )) {
                            is ReconcileVerdict.Active -> Unit
                            is ReconcileVerdict.Finished -> Unit
                            is ReconcileVerdict.StoppedByEsp -> {
                                transport.completeGoal(id)
                                finish(GotoPhase.STOPPED,
                                    "对账判定 ESP 已 STOP：${verdict.detail}", "ESP_STOP")
                                return
                            }
                            is ReconcileVerdict.NotEnqueued, null -> Unit
                            is ReconcileVerdict.Failed -> {
                                if (verdict.code == "TRANSPORT_LOST") {
                                    transport.stop(StopCallerTag.TRANSPORT_TIMEOUT,
                                        explicitGlobalStop = true)
                                } else if (verdict.code == "ESP_REBOOTED") {
                                    // The goal died with the previous boot; the local
                                    // fence is stale, not an active goal.
                                    transport.completeGoal(id)
                                }
                                fail("对账失败：${verdict.detail}", verdict.code)
                                return
                            }
                        }
                    }
                    EspTaskSubmissionState.REJECTED -> {
                        goalLive = false
                        transport.completeGoal(id)
                        fail("有限目标未被 ESP 接受：${submission.displayText()}", submission.reason)
                        return
                    }
                }
                goalLive = true
                pendingId = id
                pendingSince = now()
                pendingTimeoutMs = maxOf(goalTimeoutMs, EspFiniteGoal.budgetMs(steps) + 6_000L)
                pendingStep = step
                pendingSteps = steps
                pendingPoseBefore = pose
                pendingTarget = waypoint
                goalsSent++
                updateStatus { it.copy(goalsSent = goalsSent) }
                publish("目标 $id 已下发：${describeSteps(steps)}", "GOAL_SENT")
                delay(goalPollMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("固定目标执行中断：${e.javaClass.simpleName}", "EXCEPTION")
        } finally {
            if (goalLive) {
                transport.stop(
                    if (stopRequested) StopCallerTag.EXPLORE_CANCEL else StopCallerTag.TRANSPORT_TIMEOUT,
                    explicitGlobalStop = true,
                )
            }
            if (!stopRequested && !mutable.value.phase.isTerminal) {
                setTerminal(GotoPhase.STOPPED, "固定目标执行已结束", "ENDED")
            }
            activeSession = null
        }
    }

    // -------------------------------------------------------- C2 reconciliation

    /**
     * WP-C2 for the goto chain: identical classifier and poll budget as the
     * exploration round, and still no blind resend.
     *
     * The only sanctioned retry is the same goalId after the ESP itself confirms
     * "not enqueued" and the chassis is still. The persisted pending record is
     * cleared first so `sendGoalOnce` can persist+send once; if the retry is not
     * accepted the chain fails instead of reusing an ambiguous record.
     */
    private suspend fun reconcileUnknownSubmission(
        sentGoalId: Int,
        command: String,
        sentBoot: Long?,
        sentStopCounter: Long?,
        poseBefore: Pose2D,
    ): ReconcileVerdict? {
        publish("有限目标 $sentGoalId 提交结果未知，只读对账中", "RECONCILING")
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
                if (verdict != null) return verdict
                if (index < ExploreGoalReconciler.MAX_POLLS - 1) {
                    delay(ExploreGoalReconciler.POLL_INTERVAL_MS)
                }
            }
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
                    // The ESP proved the goal never entered its queue. Clearing the
                    // local fence for this exact ID is evidence-backed, not a replay.
                    transport.completeGoal(sentGoalId)
                    val retry = transport.sendGoalOnce(sentGoalId, command)
                    when (retry.state) {
                        EspTaskSubmissionState.ACCEPTED -> return ReconcileVerdict.Active
                        EspTaskSubmissionState.UNKNOWN -> Unit // poll again
                        EspTaskSubmissionState.REJECTED -> return ExploreGoalReconciler.unconfirmed(
                            "同 goalId 重试被拒绝：${retry.reason}")
                    }
                }
                retryVerdict == ReconcileVerdict.NotEnqueued && retried ->
                    return ExploreGoalReconciler.unconfirmed("同 goalId 重试后仍未入队")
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

    /** A remembered-home coordinate is only valid in the odometry epoch it was recorded in, unless relocalized in a saved map. */
    private fun epochRefusal(requested: GotoTarget, odom: ExploreOdom): Pair<String, String>? {
        if (!requested.rememberedStandingPose || requested.relocalizedInSavedMap) return null
        val boot = requested.boot
        val origin = requested.originId
        if (boot == null || origin == null) {
            return "家位姿缺少里程计启动标识，拒绝在新地图纪元中猜坐标" to "HOME_EPOCH_UNKNOWN"
        }
        if (odom.boot != boot || odom.originId != origin) {
            return Pair(
                "家位姿属于旧里程计纪元（boot=$boot/origin=$origin，当前 boot=${odom.boot}/origin=${odom.originId}）；请重新记住当前位置为家",
                "HOME_EPOCH_CHANGED",
            )
        }
        return null
    }

    private suspend fun awaitPostMoveSweep(baseline: Long?) {
        if (baseline == null) return
        awaitAcceptedSweepAdvance(
            baseline = baseline,
            polls = MOVE_END_POLLS,
            pollMs = MOVE_END_POLL_MS,
            read = { sensors.readLidarMapInfo() },
        )
    }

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

    private fun describeSteps(steps: List<EspFiniteGoal.Step>): String =
        if (steps.size == 1) describeStep(steps.single())
        else "连续${steps.size}段：" + steps.joinToString(" → ") { describeStep(it) }

    private fun describeStep(step: EspFiniteGoal.Step): String = when (step) {
        is EspFiniteGoal.Step.Move -> "前进 ${step.millimetres}mm（PWM ${step.pwm}）"
        is EspFiniteGoal.Step.Turn -> "转向 ${step.degrees}°"
        is EspFiniteGoal.Step.Arc -> "弧线 R${step.radiusMm} ${step.degrees}°"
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
        setTerminal(GotoPhase.FAILED, detail, reason)
        return false
    }

    private fun finish(
        phase: GotoPhase,
        detail: String,
        reason: String,
    ) {
        setTerminal(phase, detail, reason)
    }

    private fun setTerminal(phase: GotoPhase, detail: String, reason: String) {
        synchronized(lock) {
            if (mutable.value.phase.isTerminal) return
            mutable.value = mutable.value.copy(phase = phase, detail = detail, reason = reason)
            if (!terminalNotified) {
                terminalNotified = true
                notifyTerminal(mutable.value)
            }
        }
    }

    /** Publishes a running status unless a terminal state has already won (e.g. operator STOP). */
    private fun publish(detail: String, reason: String) {
        updateStatus {
            it.copy(phase = GotoPhase.RUNNING, detail = detail, reason = reason)
        }
    }

    /**
     * Compare-and-set status update that never overwrites a terminal phase. A STOP
     * from the operator thread and the loop's next progress update cannot race the
     * visible state back to RUNNING.
     */
    private fun updateStatus(block: (GotoStatus) -> GotoStatus) {
        while (true) {
            val current = mutable.value
            if (current.phase.isTerminal) return
            if (mutable.compareAndSet(current, block(current))) return
        }
    }

    private companion object {
        /** Fixed-goal precision arrival radius (12 cm, tightened from 30 cm explore threshold). */
        const val GOTO_FINAL_ARRIVAL_M = 0.12

        /** Maximum consecutive contact-inferred detour attempts before failing safely. */
        const val MAX_CONTACT_DETOURS = 3

        /** A2 MOVE-end wait: 5 polls × 300 ms ≈ 1500 ms. */
        const val MOVE_END_POLLS = 5
        const val MOVE_END_POLL_MS = 300L

        /** C2 "chassis still" tolerance for the single same-goal retry. */
        const val RECONCILE_STILL_TOLERANCE_M = 0.02
    }
}
