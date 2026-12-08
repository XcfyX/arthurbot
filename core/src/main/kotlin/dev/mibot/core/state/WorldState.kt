package dev.mibot.core.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import dev.mibot.core.safety.MotionEvidence

enum class SystemState { BOOT, READY, SLEEP, CHARGING, FAULT, EMERGENCY }
enum class InteractionState { IDLE, ATTENDING, LISTENING, THINKING, SPEAKING }
enum class BodyState { STOPPED, ROTATING, MOVING, TRACKING, DOCKING }
enum class BodyType { MOCK, USB }
enum class BrainStatus { IDLE, RUNNING, UNAVAILABLE, ERROR }
enum class ActionResult { SUCCESS, FAILED, CANCELLED, BLOCKED, TIMEOUT, UNAVAILABLE }
/**
 * The task axis, independent of [SystemState], [InteractionState] and [BodyState].
 *
 * A task is one accepted request being carried out. Where it is says nothing about whether the system
 * is ready, what the interaction is doing or whether the body is moving, so it is never folded into
 * any of those enums and never derived from them. The turn that owns the task writes it, and STOP or
 * that turn writes its terminal value.
 */
enum class TaskPhase { PENDING, RUNNING, COMPLETED, FAILED, CANCELLED }
/**
 * Where the body is, plus how much that claim is worth.
 *
 * [simulated] says the number was produced by a software model rather than a real body, and stays true
 * for every model-backed body. [valid] is a separate axis: true only when the pose is a live sample
 * from the source named in [source]. A pose that is unknown, stale, invalid or from another boot keeps
 * its numbers unclaimed (`valid = false`) rather than presenting a default zero or the last commanded
 * target as if it were a measurement. Both default to the conservative side so an old construction
 * never gains authority it did not ask for.
 */
data class Pose(
    val xM: Double = 0.0,
    val yM: Double = 0.0,
    val headingRad: Double = 0.0,
    val simulated: Boolean = true,
    val valid: Boolean = false,
    val source: String? = null,
)
data class SystemInfo(val runtimeState: SystemState = SystemState.BOOT, val uptimeMs: Long = 0)
data class PhoneInfo(val batteryPercent: Int? = null, val charging: Boolean? = null, val batteryTemperatureC: Double? = null, val networkAvailable: Boolean = false,
    val processPssMb: Double? = null, val processCpuPercent: Double? = null, val thermalStatus: Int? = null, val resourceAtMs: Long? = null)
data class BrainInfo(val status: BrainStatus = BrainStatus.IDLE, val provider: String = "mock", val modelName: String? = null, val lastLatencyMs: Long? = null, val advancedBrainUsed: Boolean = false)
/**
 * Terminal Brain-facing outcome of a canonical proposal.
 *
 * ACCEPTED and EXECUTING are progress, never a result: the body's acknowledgement is not completion.
 * Only COMPLETED/FAILED/CANCELLED, mapped from the Runtime's own terminal status, close a turn.
 */
enum class BrainFeedbackMode { REPLY, CLARIFY, ESCALATE, NOOP, REJECTED, UNSUPPORTED, ACCEPTED, EXECUTING, COMPLETED, FAILED, CANCELLED }
/** Untrusted model content: separate from observed facts, memory and executable Skills. */
data class BrainFeedback(val mode: BrainFeedbackMode, val text: String = "")
data class InteractionInfo(val interactionState: InteractionState = InteractionState.IDLE, val userSpeaking: Boolean = false, val lastUserText: String = "", val lastRobotText: String = "", val brainFeedback: BrainFeedback? = null)
data class BodyInfo(val bodyConnected: Boolean = false, val bodyType: BodyType = BodyType.MOCK, val motionState: BodyState = BodyState.STOPPED, val pose: Pose = Pose(), val obstacleBlocked: Boolean = false, val robotBatteryPercent: Int? = null, val wheelRpm: List<Double>? = null)
data class TaskInfo(val currentTask: String? = null, val currentSkill: String? = null, val lastAction: String? = null, val lastActionResult: ActionResult? = null, val detail: String? = null, val resultSequence: Long = 0, val autonomous: Boolean = false, val clarificationNeeded: Boolean = false,
    /**
     * Explicit task lifecycle and the step being executed, all with defaults so every existing
     * construction and reader keeps working. [phase] is the independent task axis; [stepId] is the
     * 1-based step of [stepTotal] that is in flight or was last settled, which is what an upper layer
     * (Brain feedback, UI, journal) reads to show progress instead of parsing [detail].
     */
    val phase: TaskPhase? = null, val taskId: Long = 0, val stepId: Int? = null,
    val stepIndex: Int = 0, val stepTotal: Int = 0)
data class PerceptionInfo(val cameraAvailable: Boolean? = null, val cameraRunning: Boolean = false, val personVisible: Boolean? = null, val visibleObjects: List<String>? = null,
    val cameraHealthy: Boolean? = null, val lastFrameAtMs: Long? = null, val frameId: Long = -1,
    val objects: List<DetectedObject>? = null, val personCount: Int? = null, val primaryPerson: DetectedObject? = null,
    val personFirstSeenAtMs: Long? = null, val personLastSeenAtMs: Long? = null, val personTrackingDurationMs: Long = 0,
    val personRecentlyLost: Boolean = false, val sceneBrightness: Double? = null, val motionDetected: Boolean? = null,
    val sceneChanged: Boolean? = null, val perceptionLatencyMs: Long? = null, val inferenceFps: Double = 0.0,
    val frontCamera: Boolean? = null, val frameRotationDegrees: Int? = null, val imageMirrored: Boolean = false,
    val meanInferenceLatencyMs: Double? = null, val p95InferenceLatencyMs: Long? = null,
    val cameraFps: Double = 0.0, val droppedFrames: Long = 0, val provider: String? = null, val error: String? = null,
    /**
     * C3 forward clearance: the one metre-carrying fact the forward-motion gate reads.
     * Null means no depth source is wired, which is NOT the same as "clear".
     */
    val forwardClearance: dev.mibot.core.perception.ForwardClearance? = null,
    /** Installer-only unverified ground-contact guesses, NOT navigation clearance. */
    val groundContactCandidates: List<dev.mibot.core.vision.GroundContactCandidate> = emptyList(),
    val groundContactStatus: String = "CALIBRATION_REQUIRED")
/**
 * Why the Runtime's motion STOP latch is standing.
 *
 * The latch alone says "explicit authorisation is required"; it does not say whether the body was
 * actually moving when the session went away. The App may only compensate a STOP automatically when
 * the cause is safe (nothing was moving) or when the firmware boot proves the old motion state is
 * gone. An interruption while the chassis was live is `UNCONFIRMED_MOTION_INTERRUPT` and is never
 * auto-compensated on the same boot.
 */
enum class MotionStopLatchCause {
    /** No latch; the Runtime is not holding a STOP. */
    NONE,
    /** Cold start, reconnect or background stop that happened while the chassis was not live. */
    INITIAL_OR_RECONNECT_DEFAULT,
    /** The link/session was lost while the chassis was armed/moving in this firmware boot. */
    UNCONFIRMED_MOTION_INTERRUPT,
    /** The operator pressed STOP/ESTOP explicitly in this process. */
    USER_STOP,
}

/**
 * The firmware snapshot the automatic stop handshake is allowed to read.
 *
 * Every field is a captured observation, never a request. [armed] defaults to true and [stationary]
 * to false so a construction that forgot a field can only refuse, never authorize. [statusElapsedMs]
 * is the `elapsedRealtime` timestamp at which the STATUS this snapshot came from was received; the
 * policy derives its age from the current `elapsedRealtime`, so a snapshot can go stale while it
 * waits.
 */
data class MotionStopFirmwareSnapshot(
    val firmwareBootId: Long = 0,
    val armed: Boolean = true,
    val owner: String = "UNKNOWN",
    val stopped: Boolean = false,
    val stationary: Boolean = false,
    val estopLatched: Boolean? = null,
    val statusElapsedMs: Long = 0,
    val observedAtElapsedMs: Long = 0,
)

data class SafetyInfo(val motionStopLatch: Boolean = false, val motionEpoch: Long = 0,
    val bodySession: Long = 0, val evidence: MotionEvidence? = null, val lastDenial: String? = null,
    val stopConfirmed: Boolean = true,
    /**
     * The attribution of the current [motionStopLatch]. NONE while no latch stands. Written only from
     * the latch edge in the App; never inferred from a request that was merely sent.
     */
    val motionStopLatchCause: MotionStopLatchCause = MotionStopLatchCause.NONE,
    /**
     * Firmware boot id in which motion was last authorised in this process. `null` means no motion
     * was authorised yet, so there is no interrupted-motion evidence to carry across a reconnect.
     */
    val lastActiveMotionBootId: Long? = null,
    /** Latest firmware standstill snapshot captured for the automatic stop handshake. */
    val firmwareMotionSnapshot: MotionStopFirmwareSnapshot? = null,
)

/**
 * Pure attribution for the Runtime's STOP latch edge.
 *
 * The App knows whether the operator pressed STOP itself and whether it had authorised motion in
 * the current firmware boot. It deliberately never guesses "it was probably idle": an unknown boot
 * or a motion authorised in the same boot is reported as an unconfirmed interruption, which the
 * auto-stop gate refuses.
 */
object MotionStopLatchRules {
    const val UNKNOWN_BOOT = 0L

    fun attribute(
        latchRaised: Boolean,
        userStop: Boolean,
        lastActiveMotionBootId: Long?,
    ): MotionStopLatchCause = when {
        !latchRaised -> MotionStopLatchCause.NONE
        userStop -> MotionStopLatchCause.USER_STOP
        lastActiveMotionBootId == null || lastActiveMotionBootId <= UNKNOWN_BOOT ->
            MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT
        // A motion was authorised in this process. Whether the chassis was actually live at the
        // edge is not provable here, so it is reported as an interruption; the auto-stop gate may
        // still accept it only through a firmware boot change.
        else -> MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT
    }

    /** Causes that are safe to compensate automatically without a boot-change proof. */
    fun causeIsSafe(cause: MotionStopLatchCause): Boolean =
        cause == MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT ||
            cause == MotionStopLatchCause.USER_STOP

    /**
     * An ESP reboot destroys the previous motion state: a motion authorised in [lastActiveMotionBootId]
     * cannot still be running on [observedBootId]. `0` is never usable as proof.
     */
    fun bootProvesRestart(lastActiveMotionBootId: Long?, observedBootId: Long?): Boolean =
        lastActiveMotionBootId != null && lastActiveMotionBootId > UNKNOWN_BOOT &&
            observedBootId != null && observedBootId > UNKNOWN_BOOT &&
            observedBootId != lastActiveMotionBootId
}

/**
 * Builds the standstill snapshot from one link's STATUS fields.
 *
 * `stopped` is the firmware's own output state (`armed == false` and all four PWM duties zero),
 * `stationary` additionally requires all four measured wheel speeds to be zero and the e-stop latch
 * to be explicitly false. A link that does not report measured cps (BLE STATUS has no speed field)
 * leaves `stationary = false`, so it cannot be used for the automatic handshake.
 */
object MotionStopFirmwareSnapshotRules {
    /** Measured speed below this counts as zero; it is noise around a stopped wheel, not motion. */
    const val STATIONARY_CPS_EPSILON = 0.5

    fun fromStatus(
        firmwareBootId: Long,
        armed: Boolean,
        owner: String,
        pwm: List<Int>,
        measuredCps: List<Double>,
        estopLatched: Boolean?,
        statusElapsedMs: Long,
        observedAtElapsedMs: Long,
    ): MotionStopFirmwareSnapshot {
        val outputsZero = pwm.size == 4 && pwm.all { it == 0 }
        val stopped = firmwareBootId > 0L && !armed && outputsZero
        val speedsZero = measuredCps.size == 4 &&
            measuredCps.all { it.isFinite() && kotlin.math.abs(it) < STATIONARY_CPS_EPSILON }
        val stationary = stopped && speedsZero && estopLatched == false
        return MotionStopFirmwareSnapshot(
            firmwareBootId = firmwareBootId,
            armed = armed,
            owner = owner,
            stopped = stopped,
            stationary = stationary,
            estopLatched = estopLatched,
            statusElapsedMs = statusElapsedMs,
            observedAtElapsedMs = observedAtElapsedMs,
        )
    }
}

/** One connected link's STOP evidence, as `SafetyStopProof.prove` classified it. */
data class LinkStopGate(
    val link: String,
    val connected: Boolean,
    val proven: Boolean,
    /** `SafetyStopProof.Unproven.reason`; null when proven or disconnected. */
    val unprovenReason: String? = null,
)

sealed interface AutoStopVerdict {
    data object Allowed : AutoStopVerdict
    data class Refused(val code: String, val detail: String = "") : AutoStopVerdict
}

/**
 * The single condition under which the App may compensate a standing STOP automatically.
 *
 * Gemini 2026-12-01 round 3: retain the per-link readiness invariant and send the STOP on each
 * link's own non-latching channel. The automatic path is only allowed when
 *  - the cause is safe, or the firmware boot proves the interrupted motion is gone;
 *  - every connected but unproven link failed for exactly `NO_STOP_IN_SESSION` (any other
 *    refusal means something more than "no STOP was sent in this session");
 *  - a ≤500 ms fresh STATUS proves the whole chassis stopped: latch false, not armed, stopped,
 *    all four measured speeds zero, owner not SERIAL.
 * Anything else is a refusal; the caller must fail closed.
 */
object MotionStopAutoStop {
    const val MAX_STATUS_AGE_MS = 500L
    const val HAND_SHAKE_TIMEOUT_MS = 400L
    const val REASON_NO_STOP_IN_SESSION = "NO_STOP_IN_SESSION"
    const val OWNER_SERIAL = "SERIAL"
    const val OWNER_USB = "USB"

    fun canAutoStopHandshake(
        cause: MotionStopLatchCause,
        lastActiveMotionBootId: Long?,
        snapshot: MotionStopFirmwareSnapshot?,
        links: List<LinkStopGate>,
        nowElapsedMs: Long,
    ): AutoStopVerdict {
        if (cause == MotionStopLatchCause.NONE) {
            return AutoStopVerdict.Refused("NO_LATCH_CAUSE")
        }
        if (!MotionStopLatchRules.causeIsSafe(cause) &&
            !MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId, snapshot?.firmwareBootId)
        ) {
            return AutoStopVerdict.Refused(
                "UNCONFIRMED_MOTION_SAME_BOOT",
                "cause=$cause lastBoot=${lastActiveMotionBootId ?: "NONE"} " +
                    "firmwareBoot=${snapshot?.firmwareBootId ?: "NONE"}",
            )
        }
        val connected = links.filter { it.connected }
        if (connected.isEmpty()) return AutoStopVerdict.Refused("NO_CONNECTED_LINK")
        val unproven = connected.filter { !it.proven }
        if (unproven.isEmpty()) return AutoStopVerdict.Refused("ALREADY_PROVEN")
        val blocked = unproven.filter { it.unprovenReason != REASON_NO_STOP_IN_SESSION }
        if (blocked.isNotEmpty()) {
            return AutoStopVerdict.Refused(
                "OTHER_REFUSAL",
                blocked.joinToString(",") { "${it.link}:${it.unprovenReason ?: "UNKNOWN"}" },
            )
        }
        if (snapshot == null) return AutoStopVerdict.Refused("NO_FIRMWARE_STATUS")
        if (snapshot.firmwareBootId <= MotionStopLatchRules.UNKNOWN_BOOT) {
            return AutoStopVerdict.Refused("NO_FIRMWARE_BOOT")
        }
        val age = nowElapsedMs - snapshot.statusElapsedMs
        if (snapshot.statusElapsedMs <= 0L || age !in 0..MAX_STATUS_AGE_MS) {
            return AutoStopVerdict.Refused("STATUS_STALE", "statusAgeMs=$age")
        }
        if (snapshot.estopLatched != false) {
            return AutoStopVerdict.Refused("ESTOP_LATCHED_OR_UNKNOWN")
        }
        if (snapshot.armed) return AutoStopVerdict.Refused("ARMED")
        if (!snapshot.stopped) return AutoStopVerdict.Refused("NOT_STOPPED")
        if (!snapshot.stationary) return AutoStopVerdict.Refused("NOT_STATIONARY")
        if (snapshot.owner == OWNER_SERIAL || snapshot.owner == OWNER_USB) {
            return AutoStopVerdict.Refused("OWNER_EXTERNAL_SERIAL")
        }
        return AutoStopVerdict.Allowed
    }
}

/**
 * The persistent refusal banner state (composition deferred to the UI batch).
 *
 * The state flow carries a Chinese conclusion, the per-link detail, the next operator action and a
 * compact diagnostic code, so the banner never has to re-derive policy from raw flags.
 */
data class MotionRefusalUiState(
    val code: String,
    val headline: String,
    val detail: String,
    val nextStep: String,
    val links: List<String> = emptyList(),
    val diagnostic: String = code,
)

/** Maps a refusal code to the banner copy. It never turns a refusal into permission. */
object MotionRefusalText {
    fun of(
        code: String,
        cause: MotionStopLatchCause,
        detail: String = "",
        links: List<String> = emptyList(),
    ): MotionRefusalUiState {
        val headline = when {
            code == "NOT_FOREGROUND" -> "App 不在前台"
            code == "RUNTIME_NOT_READY" -> "机器人当前不能开始运动"
            code == "STOP_NOT_CONFIRMED" -> "STOP 尚未确认"
            code.startsWith("LINK_PROOF") -> "链路停止证据不足"
            code.startsWith("AUTO_STOP_REFUSED") -> "不能自动补发 STOP"
            code == "AUTO_STOP_FAILED" -> "自动补发 STOP 未获确认"
            code == "AUTO_STOP_IN_PROGRESS" -> "正在补发 STOP"
            else -> "暂时不能开始运动"
        }
        val nextStep = when {
            code == "NOT_FOREGROUND" -> "回到 App 前台后再开始。"
            code == "RUNTIME_NOT_READY" -> "先结束当前任务或复位急停，再开始。"
            code == "STOP_NOT_CONFIRMED" -> "再点一次底部红色 STOP，或点按底盘确认其已停止。"
            code.contains("OWNER_EXTERNAL_SERIAL") -> "断开占用底盘的串口/电脑，然后重试。"
            code.contains("ESTOP_LATCHED") -> "先手动清除底盘急停锁存，再开始。"
            code.contains("STATUS_STALE") || code.contains("NO_FIRMWARE_STATUS") ->
                "等底盘状态刷新后再试，或先点底部红色 STOP。"
            code.contains("NOT_STATIONARY") || code.contains("NOT_STOPPED") ->
                "确认底盘完全静止后重试，或先点底部红色 STOP。"
            code == "AUTO_STOP_IN_PROGRESS" -> "已在各链路补发停止，等确认后重试。"
            else -> "先点一次底部红色 STOP，等它确认停止后再开始。"
        }
        val causeText = when (cause) {
            MotionStopLatchCause.NONE -> ""
            MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT -> "本次 STOP 来自启动/重连时的默认锁存。"
            MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT ->
                "上次运动在没有确认停止的情况下中断，且底盘没有重启记录；不会自动补发 STOP。"
            MotionStopLatchCause.USER_STOP -> "本次 STOP 由操作者按下。"
        }
        val body = listOfNotNull(causeText.takeIf { it.isNotBlank() }, detail.takeIf { it.isNotBlank() })
            .joinToString(" ")
        return MotionRefusalUiState(
            code = code,
            headline = headline,
            detail = body.ifBlank { headline },
            nextStep = nextStep,
            links = links,
            diagnostic = (listOf(code, cause.name) + links).joinToString(" | "),
        )
    }
}

/**
 * 云台（头部偏航轴）的观测，canonical v1.3 起随 payload 上送。
 *
 * [yawDeg] 是**应用侧估算角**（正值 = 向左 / CCW）：飞利浦 DLK35102 没有绝对角度回读，
 * 所以未知就是 null，绝不写 0 冒充"回中"。[healthy] 只有真的收到过状态才非 null。
 * 这里只描述观测，不参与任何授权判定。
 */
data class GimbalInfo(
    val connected: Boolean = false,
    /** 设备状态机名（DISCONNECTED/CONNECTING/READY/ROTATING/DONE/ERROR），未知为 null。 */
    val state: String? = null,
    /** true 仅当设备报告 READY/DONE；ERROR 为 false；没有状态就是 null。 */
    val healthy: Boolean? = null,
    val yawDeg: Double? = null,
)

data class WorldState(val system: SystemInfo = SystemInfo(), val phone: PhoneInfo = PhoneInfo(), val brain: BrainInfo = BrainInfo(), val interaction: InteractionInfo = InteractionInfo(), val body: BodyInfo = BodyInfo(), val task: TaskInfo = TaskInfo(), val perception: PerceptionInfo = PerceptionInfo(), val living: LivingInfo = LivingInfo(), val navigation: NavigationInfo = NavigationInfo(), val safety: SafetyInfo = SafetyInfo(), val gimbal: GimbalInfo = GimbalInfo())

class WorldStateStore(initial: WorldState = WorldState()) {
    private val mutable = MutableStateFlow(initial)
    val state: StateFlow<WorldState> = mutable.asStateFlow()
    val value get() = mutable.value
    fun update(transform: (WorldState) -> WorldState) = mutable.update(transform)
    fun observe(observation: PerceptionObservation) = update { world ->
        val before = world.perception
        if (observation.frameId <= before.frameId || observation.capturedAtMs <= (before.lastFrameAtMs ?: -1)) world
        else {
            val persons = observation.detections.filter { it.className == "person" && it.confidence >= .4 }
            world.copy(perception = before.copy(cameraHealthy = true, lastFrameAtMs = observation.capturedAtMs,
                frameId = observation.frameId, objects = observation.detections, personVisible = persons.isNotEmpty(),
                personCount = persons.size, primaryPerson = persons.maxByOrNull { it.confidence },
                visibleObjects = observation.detections.map { it.className }.distinct(),
                sceneBrightness = observation.brightness, motionDetected = observation.motion?.let { it > .07 },
                sceneChanged = observation.motion?.let { it > .2 }, perceptionLatencyMs = observation.latencyMs,
                provider = observation.source, error = null))
        }
    }

    /**
     * Publish a C3 forward clearance.
     *
     * Older observations are dropped, same as frames: a slow depth producer must not overwrite a
     * newer clearance and make the robot believe it is farther from a wall than it is.
     */
    fun observe(clearance: dev.mibot.core.perception.ForwardClearance) = update { world ->
        val before = world.perception.forwardClearance
        if (before != null && clearance.observedAtMs < before.observedAtMs) world
        else world.copy(perception = world.perception.copy(forwardClearance = clearance))
    }
}
