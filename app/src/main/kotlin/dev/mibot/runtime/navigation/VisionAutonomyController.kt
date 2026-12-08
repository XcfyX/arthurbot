package dev.mibot.runtime.navigation

import android.content.Context
import android.os.SystemClock
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.esp.StopCallerTag
import dev.mibot.core.navigation.*
import dev.mibot.core.state.WorldStateStore
import dev.mibot.runtime.perception.AndroidPerception
import dev.mibot.runtime.perception.GroundCameraCalibration
import dev.mibot.runtime.perception.VisionNavigationFrames
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot

internal data class VisionNavStatus(
    val active: Boolean = false,
    val phase: String = "IDLE",
    val detail: String = "",
    val segmentsFinished: Int = 0,
    val freeCells: Int = 0,
    val blockedCells: Int = 0,
    val cells: List<LocalGridSample> = emptyList(),
    val pose: LocalRobotPose? = null,
    val movesFinished: Int = 0,
    val turnsFinished: Int = 0,
    val lastGoalResult: String = "",
    val odometryDiagnostic: String = "",
)

/**
 * Explicitly started short-range, stop-and-reobserve ESP navigator.
 * Uses CameraX and unified ESP BLE/Wi-Fi goal/odometry interfaces; it never
 * constructs another camera pipeline or sends joystick PWM.
 *
 * It is limited to one 2.0 m local goal on an observed flat floor. Unknown
 * floor, failed calibration, lost camera/ESP/pose, a takeover or uncertain
 * transport goal response all terminate it; there is no blind resume or replay.
 */
internal class VisionAutonomyController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val transport: VisionEspTransport,
    private val perception: AndroidPerception,
    private val world: WorldStateStore,
    private val motionEnabled: () -> Boolean,
) {
    private val mutable = MutableStateFlow(VisionNavStatus())
    val status = mutable.asStateFlow()
    private var job: Job? = null
    /** Armed before a goal submission can suspend; settles to one global STOP even on cancellation. */
    private val goalFence = VisionGoalStopFence { transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true) }
    @Volatile private var observingOnly = true
    private var authorisedMotionEpoch: Long = -1L
    private var authorisedEspStopCounter: Long? = null
    private var authorisedMode = ""
    private var authorisedBoot = -1L
    private val random = SecureRandom()
    private val guard = Any()

    fun start(forwardM: Double, leftM: Double, bodyLengthM: Double, bodyWidthM: Double,
        observeOnly: Boolean = false) {
        synchronized(guard) {
            if (job?.isActive == true) return
            if (!observeOnly && !motionEnabled()) {
                mutable.value = VisionNavStatus(detail = "自主避障实验开关未开启")
                return
            }
            if (!forwardM.isFinite() || !leftM.isFinite() ||
                forwardM !in 0.20..1.8 || leftM !in -0.8..0.8 ||
                !bodyLengthM.isFinite() || bodyLengthM !in .15..0.55 ||
                !bodyWidthM.isFinite() || bodyWidthM !in .15..0.55) {
                mutable.value = VisionNavStatus(detail = "目标超出局部试行范围")
                return
            }
            if (!GroundCameraCalibration.verified(context, true)) {
                mutable.value = VisionNavStatus(detail = "请先完成两处已知距离标定")
                return
            }
            if (perception.cameraFacing.value != "front" ||
                !world.value.perception.cameraRunning) {
                mutable.value = VisionNavStatus(detail = "请开启正面摄像头")
                return
            }
            val espState = transport.snapshot()
            val stopCount = espState.stopCounter
            // Static mapping only reads ESP odometry and never submits a goal, so a motion
            // STOP latch must not gate it. Motion still requires the full STOP authority.
            if (!observeOnly) {
                if (stopCount == null || !espState.stopped ||
                    !world.value.safety.stopConfirmed) {
                    mutable.value = VisionNavStatus(detail = "STOP 尚未确认；请先确认 ESP 已停止")
                    return
                }
                authorisedMotionEpoch = world.value.safety.motionEpoch
                authorisedEspStopCounter = stopCount
            }
            authorisedMode = espState.mode
            authorisedBoot = espState.boot ?: -1L
            if (!connectedAndNotTakenOver(requireMotionAuthority = !observeOnly)) {
                mutable.value = VisionNavStatus(detail = "ESP 离线或手动控制正在占用")
                return
            }
            // Circumscribed circle covers wheel protrusions and rotation sweep.
            val radius = hypot(bodyLengthM / 2, bodyWidthM / 2) + .02
            observingOnly = observeOnly
            job = scope.launch { execute(forwardM, leftM, radius, observeOnly) }
        }
    }

    /** Stop before a new manual gesture, never dispatch an old goal afterwards. */
    fun cancelForManualTakeover(): Boolean {
        if (synchronized(guard) { job?.isActive == true }) {
            stop(StopCallerTag.DIR_PAD_RELEASE)
            return true
        }
        return false
    }

    fun stopMotionWhenExperimentDisabled() {
        if (synchronized(guard) { job?.isActive == true && !observingOnly }) stop(StopCallerTag.TRANSPORT_TIMEOUT)
    }

    fun stop(callerTag: StopCallerTag) {
        val (running, motion) = synchronized(guard) {
            (job?.isActive == true) to !observingOnly
        }
        if (running) {
            job?.cancel()
            if (motion) transport.stop(callerTag, explicitGlobalStop = true)
            mutable.value = mutable.value.copy(active = false,
                phase = "STOPPED", detail = "人工停止")
        }
    }

    fun close() = stop(StopCallerTag.APP_LIFECYCLE_PAUSE)

    /** Which link/ownership precondition actually failed, for the operator-facing detail. */
    private fun linkFailure(): String {
        val state = transport.snapshot()
        val runtime = world.value.system.runtimeState
        return when {
            !state.connected -> "ESP 未连接（${state.mode}）"
            state.fault -> "ESP 故障"
            state.armed -> "ESP 已 ARM"
            state.holding -> "手动按住中"
            state.foreignOwner -> "其他控制端占用"
            state.identityConflict -> "ESP 启动标识冲突"
            state.boot != authorisedBoot -> "ESP 重启 ${authorisedBoot}→${state.boot}"
            state.mode != authorisedMode -> "链路模式变化 $authorisedMode→${state.mode}"
            runtime == dev.mibot.core.state.SystemState.FAULT -> "运行时故障"
            !world.value.safety.stopConfirmed -> "STOP 未确认"
            world.value.safety.motionEpoch != authorisedMotionEpoch -> "运动 epoch 变化"
            state.stopCounter != authorisedEspStopCounter -> "ESP STOP 计数变化"
            runtime == dev.mibot.core.state.SystemState.EMERGENCY -> "急停锁存"
            else -> "未知"
        }
    }

    /**
     * Link/ownership checks are always required. Motion authority (confirmed STOP,
     * unchanged motion epoch and ESP stop counter) is only required when this session
     * may actually submit a finite goal; a static mapping session never sends one.
     *
     * EMERGENCY is a runtime motion latch, not a link fault: it blocks motion but must
     * not be confused with a lost link. The caller clears it explicitly before start().
     */
    private fun connectedAndNotTakenOver(requireMotionAuthority: Boolean = true): Boolean {
        val state = transport.snapshot()
        val runtime = world.value.system.runtimeState
        if (!state.connected || state.fault || state.armed || state.holding ||
            state.foreignOwner || state.identityConflict ||
            state.boot != authorisedBoot || state.mode != authorisedMode ||
            runtime == dev.mibot.core.state.SystemState.FAULT) return false
        if (!requireMotionAuthority) return true
        return world.value.safety.stopConfirmed &&
            world.value.safety.motionEpoch == authorisedMotionEpoch &&
            state.stopCounter == authorisedEspStopCounter &&
            runtime != dev.mibot.core.state.SystemState.EMERGENCY
    }

    private fun parseOdom(json: org.json.JSONObject, sampledAtMs: Long): LocalRobotPose? {
        val boot = json.optLong("boot", 0)
        val origin = json.optLong("originId", 0)
        val age = json.optLong("ageMs", -1)
        val x = json.optDouble("xMm", Double.NaN)
        val y = json.optDouble("yMm", Double.NaN)
        val heading = json.optDouble("headingDeg", Double.NaN)
        if (boot <= 0 || origin <= 0 || age !in 0..250 ||
            !x.isFinite() || !y.isFinite() || !heading.isFinite()) return null
        return LocalRobotPose(x / 1000.0, y / 1000.0,
            heading * PI / 180.0, sampledAtMs, "$boot:$origin")
    }

    private suspend fun execute(
        forwardM: Double, leftM: Double, footprintRadiusM: Double,
        observeOnly: Boolean,
    ) = coroutineScope {
        val poses = ArrayDeque<LocalRobotPose>()
        val poseGuard = Any()
        // Reset observation pairing when ESP advances boot/origin.
        var epochChangedAtMs = -1L
        var frameSeen = -1L
        var completed = false
        val fusion = VisionLocalMap(bodyRadiusM = footprintRadiusM)
        val opticalMount = GroundCameraCalibration.readMount(context, true)
        val cameraMount = opticalMount?.let { LocalCameraMount(it.forwardM, it.leftM) }
            ?: LocalCameraMount(.0, .0)
        val poller = launch {
            while (isActive) {
                val readStartedAt = SystemClock.elapsedRealtime()
                val response = transport.readOdometry()
                val p = response?.let { parseOdom(it.payload, it.sampledAtMs) }
                mutable.value = mutable.value.copy(odometryDiagnostic =
                    "${response?.source ?: "EMPTY"} read=${SystemClock.elapsedRealtime() - readStartedAt}ms " +
                        "age=${response?.conservativeAgeMs} accepted=${p != null}")
                if (response != null && p != null) synchronized(poseGuard) {
                    if (poses.isNotEmpty() && poses.last().epoch != p.epoch) {
                        poses.clear()
                        // A frame captured before this reset was observed must
                        // never be projected into the new ESP coordinate frame.
                        epochChangedAtMs = response.readAtMs
                    }
                    poses.addLast(p)
                    while (poses.size > 32) poses.removeFirst()
                }
                delay(160L)
            }
        }
        // BLE odometry arrives at roughly 5 Hz with a ~210 ms conservative sample age, so a
        // 350 ms freshness window drops samples between successful reads and aborts the run.
        // Static mapping never moves the robot, so an older pose is harmless there; a motion
        // session keeps a much tighter window because the pose must describe where it is now.
        val poseWindowMs = if (observeOnly) 2_000L else 800L
        val pairWindowMs = if (observeOnly) 700L else 150L
        fun latestPose(): LocalRobotPose? = synchronized(poseGuard) {
            poses.lastOrNull()?.takeIf {
                SystemClock.elapsedRealtime() - it.timestampMs in 0..poseWindowMs }
        }
        fun matchedPose(at: Long): LocalRobotPose? = synchronized(poseGuard) {
            if (epochChangedAtMs >= 0L && at < epochChangedAtMs) return@synchronized null
            val currentEpoch = poses.lastOrNull()?.epoch ?: return@synchronized null
            poses.filter { it.epoch == currentEpoch }
                .minByOrNull { abs(it.timestampMs - at) }
                ?.takeIf { abs(it.timestampMs - at) <= pairWindowMs }
        }
        fun acceptFrame() {
            val frame = VisionNavigationFrames.latest.value ?: return
            if (frame.capturedAtMs <= frameSeen) return
            // If no synchronized pose exists yet, retry this frame on the next tick.
            val paired = matchedPose(frame.capturedAtMs) ?: return
            if (!frame.verifiedCalibration || !frame.frontFacing) return
            val observation = LocalVisualObservation(frame.capturedAtMs, paired.epoch,
                frame.frontFacing, frame.verifiedCalibration, frame.rays,
                frame.obstacles.map {
                    LocalMetricObstacle(it.range, it.bearingRad, it.radiusM,
                        it.dynamic, calibrationVerified = true)
                })
            if (fusion.accept(observation, paired, cameraMount,
                    maxPairSkewMs = pairWindowMs)) {
                frameSeen = frame.capturedAtMs
                val cells = fusion.map.snapshot(SystemClock.elapsedRealtime(), paired.epoch)
                mutable.value = mutable.value.copy(
                    freeCells = cells.count { it.state == LocalCellState.FREE },
                    blockedCells = cells.count { it.state == LocalCellState.BLOCKED },
                    cells = cells, pose = paired)
            }
        }
        /** Null when the camera path is usable; otherwise the first failing condition, readably. */
        fun cameraFailure(): String? {
            val now = SystemClock.elapsedRealtime()
            val camera = world.value.perception
            if (!camera.cameraRunning) return "相机未运行"
            if (camera.cameraHealthy != true) return "相机不健康"
            val frameAt = camera.lastFrameAtMs ?: return "无画面帧"
            if (now - frameAt !in 0..2200) return "画面帧超时 ${now - frameAt}ms"
            val nav = VisionNavigationFrames.latest.value ?: return "无深度导航帧"
            if (!nav.verifiedCalibration) return "标定未验证"
            if (!nav.frontFacing) return "非前摄"
            if (now - nav.capturedAtMs !in 0..VisionObstacleGuard.NAV_FRAME_MAX_AGE_MS) {
                return "深度导航帧超时 ${now - nav.capturedAtMs}ms"
            }
            return null
        }
        fun cameraGood(): Boolean = cameraFailure() == null
        fun imminentObstacle(step: EspFiniteGoal.Step): Boolean {
            val frame = VisionNavigationFrames.latest.value
            val age = frame?.let { SystemClock.elapsedRealtime() - it.capturedAtMs }
            return VisionObstacleGuard.imminent(step, frame?.obstacles.orEmpty(), cameraMount,
                footprintRadiusM, age, frame?.verifiedCalibration == true)
        }
        suspend fun perform(step: EspFiniteGoal.Step): Boolean {
            if (!motionEnabled() || !connectedAndNotTakenOver() || !cameraGood()) return false
            if (imminentObstacle(step)) {
                mutable.value = mutable.value.copy(detail = if (step is EspFiniteGoal.Step.Turn)
                    "车身旋转范围内有障碍，保持停止" else "前方近距离障碍，保持停止")
                return false
            }
            val motionPose = latestPose() ?: return false
            val current = transport.readGoal() ?: return false
            if (current.optBoolean("active", true)) return false
            val id = random.nextInt(Int.MAX_VALUE - 1) + 1
            val message = EspFiniteGoal.encode(id, listOf(step)) ?: return false
            if (!motionEnabled()) return false
            // `sendGoalOnce` persists the task ID before it submits and may suspend while the ESP
            // response is in flight. Arm the fence first: a cancellation in that window has already
            // reached the point where the ESP may hold the goal, so the finally must still STOP it.
            val submission = goalFence.attempt { transport.sendGoalOnce(id, message) }
            if (submission.state != EspTaskSubmissionState.ACCEPTED) {
                // A lost BLE TASKCOMMIT ack may still have started a real goal.
                // Query this ID on reconnect; never re-upload or resend it.
                val found = transport.readGoalById(id)
                mutable.value = mutable.value.copy(detail =
                    if (found?.optBoolean("found", false) == true)
                        "任务 $id 已由 ESP 接收；须查询状态，禁止自动重发"
                    else submission.displayText() + "；保留任务 ID，禁止自动重发")
                transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                goalFence.confirmNoGoal()
                return false
            }
            val start = SystemClock.elapsedRealtime()
            val deadlineMs = maxOf(10_000L, EspFiniteGoal.budgetMs(listOf(step)) + 3_000L)
            while (isActive && SystemClock.elapsedRealtime() - start <= deadlineMs) {
                acceptFrame()
                val pose = latestPose()
                val failure = when {
                    !motionEnabled() -> "实验开关已关闭"
                    !connectedAndNotTakenOver() -> "链路或控制权失效：${linkFailure()}"
                    !cameraGood() -> "视觉失效：${cameraFailure()}"
                    imminentObstacle(step) -> if (step is EspFiniteGoal.Step.Turn)
                        "车身旋转范围内有障碍" else "前方近距离障碍"
                    pose == null -> "ESP 里程计超时（${poseWindowMs}ms 内无新样本）"
                    pose.epoch != motionPose.epoch -> "ESP 里程计坐标系变化"
                    else -> null
                }
                if (failure != null) {
                    transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
                    goalFence.confirmNoGoal()
                    mutable.value = mutable.value.copy(detail = "$failure，已 STOP")
                    return false
                }
                val result = transport.readGoalById(id)
                if (result?.optBoolean("found") == true &&
                    result.optString("state") == "FINISHED") {
                    goalFence.confirmNoGoal()
                    transport.completeGoal(id)
                    mutable.value = mutable.value.copy(
                        movesFinished = mutable.value.movesFinished +
                            if (step is EspFiniteGoal.Step.Move && result.optBoolean("success")) 1 else 0,
                        turnsFinished = mutable.value.turnsFinished +
                            if (step is EspFiniteGoal.Step.Turn) 1 else 0,
                        lastGoalResult = result.toString())
                    if (!result.optBoolean("success")) {
                        val reason = result.optString("reason", "UNKNOWN")
                        // TURN_SHORT means the ESP could not hold the yaw bar on this floor:
                        // it did turn, it just settled short of tolerance. That ended the
                        // whole run after a single incomplete turn, when the correct
                        // response is to look again from the new heading. Real failures
                        // still stop the session.
                        if (reason != "TURN_SHORT") {
                            mutable.value = mutable.value.copy(detail = "ESP 执行失败：$reason")
                            return false
                        }
                        mutable.value = mutable.value.copy(detail =
                            "转向未到位（TURN_SHORT），换角度重新观察")
                    }
                    // An acknowledged ESP success is not a new visual observation.
                    // Require a camera frame captured AFTER completion before planning
                    // the next physical step; old free-space cells cannot be reused.
                    val finishedAt = SystemClock.elapsedRealtime()
                    var observed = false
                    val observeDeadline = finishedAt + 7_000L
                    while (isActive && SystemClock.elapsedRealtime() < observeDeadline) {
                        acceptFrame()
                        if (frameSeen > finishedAt && cameraGood()) {
                            observed = true
                            break
                        }
                        delay(150L)
                    }
                    if (!observed) {
                        mutable.value = mutable.value.copy(detail =
                            "动作完成后未取得新视觉观测，已暂停")
                        return false
                    }
                    return true
                }
                delay(350L)
            }
            transport.stop(StopCallerTag.TRANSPORT_TIMEOUT, explicitGlobalStop = true)
            goalFence.confirmNoGoal()
            mutable.value = mutable.value.copy(detail = "有限动作结果超时，已 STOP")
            return false
        }

        try {
            // Previous lost acknowledgement is reconciled by task ID. No replay.
            if (!transport.reconcilePending()) {
                mutable.value = VisionNavStatus(phase = "STOPPED",
                    detail = "上次 ESP 任务状态未查明；按原任务 ID 查询，不会重复启动")
                return@coroutineScope
            }
            perception.setNavigationDepthRequested(true)
            mutable.value = VisionNavStatus(active = true, phase = "OBSERVING",
                detail = "等待相机和 ESP 里程计")
            val began = SystemClock.elapsedRealtime()
            var initial: LocalRobotPose? = null
            while (isActive && SystemClock.elapsedRealtime() - began < 10_000) {
                acceptFrame()
                initial = latestPose()
                if (initial != null && cameraGood()) break
                delay(200)
            }
            val origin = initial
            if (origin == null) {
                mutable.value = mutable.value.copy(detail = "10 秒内未取得 ESP 里程计位姿")
                return@coroutineScope
            }
            val cameraProblemAtStart = cameraFailure()
            if (cameraProblemAtStart != null) {
                mutable.value = mutable.value.copy(detail = "视觉未就绪：$cameraProblemAtStart")
                return@coroutineScope
            }
            val target = LocalGridWaypoint(
                origin.xM + forwardM * cos(origin.headingRad) - leftM * sin(origin.headingRad),
                origin.yM + forwardM * sin(origin.headingRad) + leftM * cos(origin.headingRad),
            )
            var lastRouteAt = SystemClock.elapsedRealtime()
            var noRouteSince = SystemClock.elapsedRealtime()
            var scans = 0
            var steps = 0
            // Between finite goals the motors are stopped. Temporary camera or
            // odometry gaps can recover here without cancelling the navigation;
            // never use this grace while a motion goal is executing.
            var observationLostAtMs = -1L
            while (isActive && steps < 60) {
                acceptFrame()
                val pose = latestPose()
                // One readable reason per failure: a merged message made this
                // indistinguishable from a real link loss during field debugging.
                if (pose == null) {
                    val now = SystemClock.elapsedRealtime()
                    if (observationLostAtMs < 0L) observationLostAtMs = now
                    if (now - observationLostAtMs < 4_000L) {
                        mutable.value = mutable.value.copy(phase = "OBSERVING",
                            detail = "等待新的 ESP 里程计（当前窗口 ${poseWindowMs}ms）")
                        delay(180L)
                        continue
                    }
                    mutable.value = mutable.value.copy(detail = "ESP 里程计持续 4 秒无有效样本")
                    break
                }
                if (pose.epoch != origin.epoch) {
                    mutable.value = mutable.value.copy(detail =
                        "里程计坐标系变化 ${origin.epoch} → ${pose.epoch}")
                    break
                }
                if (!connectedAndNotTakenOver(requireMotionAuthority = !observeOnly)) {
                    mutable.value = mutable.value.copy(detail = "链路或控制权失效：" + linkFailure())
                    break
                }
                val cameraProblem = cameraFailure()
                if (cameraProblem != null) {
                    val now = SystemClock.elapsedRealtime()
                    if (observationLostAtMs < 0L) observationLostAtMs = now
                    if (now - observationLostAtMs < 4_000L) {
                        mutable.value = mutable.value.copy(phase = "OBSERVING",
                            detail = "等待视觉恢复：$cameraProblem")
                        delay(180L)
                        continue
                    }
                    mutable.value = mutable.value.copy(detail = "视觉持续不可用：$cameraProblem")
                    break
                }
                observationLostAtMs = -1L
                // Static acceptance shares the exact fusion/odometry path but
                // cannot reach planning, scanning or any finite motor command.
                if (observeOnly) {
                    mutable.value = mutable.value.copy(phase = "MAPPING",
                        detail = "静态建图，不发送运动指令")
                    delay(200)
                    continue
                }
                when (val next = LocalAutonomySteps.next(fusion.map, pose, target,
                    SystemClock.elapsedRealtime(), footprintRadiusM = footprintRadiusM, pwm = 90,
                    maxPoseAgeMs = poseWindowMs)) {
                    is LocalAutonomySteps.Decision.Arrived -> {
                        completed = true
                        mutable.value = mutable.value.copy(detail = "到达局部目标")
                        break
                    }
                    is LocalAutonomySteps.Decision.NoRoute -> {
                        mutable.value = mutable.value.copy(phase = "OBSERVING",
                            detail = "等待可通行证据：" + next.reason)
                        val now = SystemClock.elapsedRealtime()
                        val hasObservedFloor = fusion.map.snapshot(now, pose.epoch).any {
                            it.state == LocalCellState.FREE
                        }
                        if (hasObservedFloor && scans < LocalScanPlan.OFFSETS_DEG.size &&
                            now - noRouteSince > 1800 &&
                            cameraGood() && connectedAndNotTakenOver()) {
                            // Absolute goal-relative scan bearings avoid cumulative turn drift.
                            val goalHeading = LocalScanPlan.headingTo(
                                pose.xM, pose.yM, target.xM, target.yM)
                            when (val plan = LocalScanPlan.next(goalHeading, pose.headingRad, scans)) {
                                is LocalScanPlan.Step.Aligned -> {
                                    scans = plan.nextIndex
                                    mutable.value = mutable.value.copy(phase = "SCANNING",
                                        detail = "已对准 ${plan.offsetDeg}°，换下一方向")
                                    noRouteSince = SystemClock.elapsedRealtime()
                                    lastRouteAt = noRouteSince
                                    delay(400)
                                }
                                is LocalScanPlan.Step.Turn -> {
                                    mutable.value = mutable.value.copy(phase = "SCANNING",
                                        detail = "主动观察：转向 ${plan.turnDeg}°（目标方位 ${plan.offsetDeg}°）")
                                    if (!perform(EspFiniteGoal.Step.Turn(plan.turnDeg))) break
                                    scans = plan.nextIndex
                                    steps++
                                    mutable.value = mutable.value.copy(segmentsFinished = steps)
                                    noRouteSince = SystemClock.elapsedRealtime()
                                    lastRouteAt = noRouteSince
                                    delay(1200)
                                }
                                LocalScanPlan.Step.Exhausted -> {
                                    if (now - lastRouteAt > 12_000) break
                                    delay(250)
                                }
                                LocalScanPlan.Step.InvalidHeading -> {
                                    mutable.value = mutable.value.copy(detail =
                                        "航向数值无效（NaN/Inf），保持停止")
                                    break
                                }
                            }
                        } else {
                            if (now - lastRouteAt > 12_000) break
                            delay(250)
                        }
                    }
                    is LocalAutonomySteps.Decision.Command -> {
                        lastRouteAt = SystemClock.elapsedRealtime()
                        noRouteSince = lastRouteAt
                        // An alignment TURN is not new translation progress.
                        if (next.step is EspFiniteGoal.Step.Move) scans = 0
                        mutable.value = mutable.value.copy(phase = "MOVING",
                            detail = next.detail)
                        if (!perform(next.step)) break
                        steps++
                        mutable.value = mutable.value.copy(segmentsFinished = steps)
                        // The next step is calculated only after the previous
                        // ESP goal finished and a fresh observation is available.
                        delay(200)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.value = mutable.value.copy(detail =
                "导航中断：" + e.javaClass.simpleName)
        } finally {
            // Runs even when cancellation arrived before `sendGoalOnce` returned: the fence was armed
            // before that suspension, so a possibly accepted ESP goal is always stopped globally.
            goalFence.settle()
            poller.cancel()
            perception.setNavigationDepthRequested(false)
            mutable.value = mutable.value.copy(active = false,
                phase = if (completed) "ARRIVED" else "STOPPED")
        }
    }
}
