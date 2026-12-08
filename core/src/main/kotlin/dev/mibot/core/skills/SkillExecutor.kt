package dev.mibot.core.skills

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.vision.FactFreshness
import dev.mibot.core.vision.VisualSceneFacts
import dev.mibot.core.vision.buildVisualFacts
import dev.mibot.core.state.*
import dev.mibot.core.voice.SpeechOutputService
import dev.mibot.core.safety.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Observable refusal reason: the caller injected no guard context, so nothing may move (fail-closed). */
private const val GUARD_CONTEXT_MISSING = "GUARD_CONTEXT_MISSING"

/** canonical v1.3 超时：与注册表 `gimbal_scan_surroundings` / `observe_scene` 的 timeoutMs 同值。 */
private const val GIMBAL_SCAN_TIMEOUT_MS = 20_000L
private const val OBSERVE_SCENE_TIMEOUT_MS = 8_000L

class SkillExecutor(private val world: WorldStateStore, private val body: BodyService, private val voice: SpeechOutputService,
    private val journal: EventJournal, private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Optional head/gimbal channel for observation skills; defaults to the pure-chassis path. */
    private val gaze: GazeService = NoGazeService,
    /** Optional scene observation channel for `observe_scene`; defaults to "not wired". */
    private val scene: SceneObserver = NoSceneObserver) {
    /**
     * Previous observation, kept only so [Skill.Inspect] can derive image-space motion between two
     * looks. A degraded read never overwrites it: an empty frame would otherwise reset the motion
     * baseline on every camera hiccup and report "no movement" for something that is moving.
     */
    private var lastVisualFacts: VisualSceneFacts? = null
    /**
     * `gimbal_scan_surroundings` 去重：环视是一次多段动作（转左、转右、回中），同一个技能被执行器
     * 重入时不应再叠一圈。第二次调用直接拒绝，而不是排队等一个可能已被 STOP 取消的扫描。
     */
    private val scanInFlight = AtomicBoolean(false)
    /**
     * The base rules: checked before the caller's own guard runs and again after it.
     *
     * The epoch and deadline come from the caller ([guardContext]) and are never filled in here: the
     * comparisons `epoch != requestEpoch` and `deadlineMs <= now` have to be between values this
     * executor cannot fabricate. Filling both epochs from `world.safety.motionEpoch` and the deadline
     * from `now + 15_000` (audit B3-05) made `EPOCH_CHANGED`/`DEADLINE_EXPIRED` impossible by
     * construction. No injected context means no authority for this execution, so it is refused.
     */
    private fun defaultMotionGuard(skill: Skill, guardContext: SkillGuard?): String? {
        // Fail closed before anything else: no guard context = no motion.
        val context = guardContext?.context() ?: return GUARD_CONTEXT_MISSING
        val observedBody = body.state.value
        val w = world.value.copy(body = observedBody)
        val now = monotonicMs()
        // C3: forward travel additionally needs a fresh, valid, source-appropriate clearance.
        // Reversing away from an obstacle is never gated here.
        if (skill is Skill.Move) dev.mibot.core.perception.ForwardGate.denial(w, now, skill.distanceM)?.let { return it }
        // Fail-closed: motion needs an attributed, expiring observation. A simulated body supplies
        // its own SIMULATED observation; it has no sensors, and refusing to name that would have
        // meant either an evidence-less allow or a dead simulator.
        val evidence = w.safety.evidence ?: if (observedBody.bodyType == BodyType.MOCK && observedBody.pose.simulated) {
            SafetyValidator.simulatedEvidence(now, context.deadlineMs)
        } else null
        return (SafetyValidator.evaluate(skill, SafetyContext(w, context.epoch, context.requestEpoch,
            w.safety.bodySession, now, context.deadlineMs, motionStopLatch = w.safety.motionStopLatch,
            evidence = evidence)) as? SafetyDecision.Deny)?.reason
    }
    // A caller may only tighten the private base rules. Recheck after its callback before dispatch.
    private fun motionDenial(skill: Skill, guardContext: SkillGuard?, additionalGuard: (Skill) -> String?): String? {
        val denial = defaultMotionGuard(skill, guardContext)
            ?: additionalGuard(skill)
            ?: defaultMotionGuard(skill, guardContext)
        // One journal line per refusal at this boundary, so a blocked primitive explains itself even
        // when the caller (a navigation substep) only sees ActionResult.BLOCKED.
        if (denial != null) journal.record("safety", "SkillGuardDenied", state = skill.id, result = "BLOCKED", error = denial)
        return denial
    }

    /**
     * Gate for a **physical observation actuator** (the gimbal sweep used by [Skill.Inspect]).
     *
     * Inspect itself is not a motion skill: reading the perception snapshot must stay available in
     * STOP/EMERGENCY/FAULT. Its sweep does move a real head, so it passes the same state gate as motion
     * skills (latch, body link, obstacle block, system state) plus the caller's epoch/deadline. A denial
     * only cancels the sweep; the read-only observation path still runs. No caller context means no
     * authority to move the gimbal at all.
     */
    private fun gimbalSweepDenial(guardContext: SkillGuard?): String? {
        val context = guardContext?.context() ?: return GUARD_CONTEXT_MISSING
        val w = world.value.copy(body = body.state.value)
        ExecutionValidator.motionStateDenial(w)?.let { return it }
        if (context.epoch != context.requestEpoch) return "EPOCH_CHANGED"
        if (context.deadlineMs <= monotonicMs()) return "DEADLINE_EXPIRED"
        return null
    }

    suspend fun execute(skill: Skill, guardContext: SkillGuard? = null, motionGuard: (Skill) -> String? = { null }): SkillResult {
        currentCoroutineContext().ensureActive()
        // 底盘运动与云台运动共用**同一条** in-process 闸门（permit/epoch/STOP 锁存）；
        // 云台只是不需要底盘连接与净空那几项，不能因为"不是底盘"就绕开授权。
        if (skill.isMotion() || skill.isGimbalMotion()) {
            motionDenial(skill, guardContext, motionGuard)?.let { return SkillResult(ActionResult.BLOCKED, it) }
        }
        // One primitive gate also covers every bounded MockNavigation substep.
        val body = object : BodyService by this.body {
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
                currentCoroutineContext().ensureActive()
                if (motionDenial(Skill.Move(distanceM, speedMps), guardContext, motionGuard) != null) return ActionResult.BLOCKED
                currentCoroutineContext().ensureActive()
                return this@SkillExecutor.body.move(distanceM, speedMps)
            }
            override suspend fun rotate(angleRad: Double): ActionResult {
                currentCoroutineContext().ensureActive()
                if (motionDenial(Skill.Rotate(angleRad), guardContext, motionGuard) != null) return ActionResult.BLOCKED
                currentCoroutineContext().ensureActive()
                return this@SkillExecutor.body.rotate(angleRad)
            }
        }
        val navigation = MockNavigation(world, body, journal)
        if (skill.isNavigation()) {
            // Search is an observation-led skill: when a gimbal/head is available, take one small
            // sweep first so the chassis only has to make up the large angle. Never awaited as a
            // condition — a failed sweep must not stop navigation.
            if (skill is Skill.Search && gaze.available()) runCatching { gaze.sweep() }
            return navigation.execute(skill)
        }
        val before = world.value
        val invalid = ExecutionValidator.validate(skill, before)
        if (invalid != null) return SkillResult(ActionResult.BLOCKED, invalid)
        return when (skill) {
            Skill.Stop -> { body.stop(); SkillResult(ActionResult.SUCCESS, "已停止") }
            is Skill.Move -> {
                val result = withTimeoutOrNull(15_000) { body.move(skill.distanceM, skill.speedMps) } ?: ActionResult.TIMEOUT
                SkillResult(result, if (result == ActionResult.SUCCESS) "模拟${if (skill.distanceM < 0) "后退" else "前进"}${String.format(Locale.ROOT, "%.0f", abs(skill.distanceM) * 100)}厘米已完成" else "模拟移动：$result")
            }
            is Skill.Rotate -> rotate(body, skill.angleRad)
            is Skill.LookDirection -> lookByGimbalOrChassis(body, skill.angleRad)
            is Skill.Speak -> { say(skill.text); SkillResult(ActionResult.SUCCESS, "反馈已显示；语音状态见日志") }
            is Skill.Wait -> { delay(skill.durationMs); SkillResult(ActionResult.SUCCESS, "等待完成") }
            Skill.ReportBattery -> {
                val phone = before.phone
                say(if (phone.batteryPercent == null) "手机电量目前未知。" else "手机电量 ${phone.batteryPercent}%。${when (phone.charging) { true -> "正在接通充电电源。"; false -> "目前没有充电。"; null -> "充电状态未知。" }}")
                SkillResult(ActionResult.SUCCESS, "已读取真实手机状态")
            }
            Skill.ReportRecent -> {
                val actionName = when (before.task.lastAction) { "move" -> "移动"; "rotate", "look_direction" -> "机身旋转"; "stop" -> "停止"; "inspect" -> "观察"; "wait" -> "等待"; "report_battery" -> "查询电量"; "speak" -> "语音反馈"; else -> "最近的交互" }
                val resultName = when (before.task.lastActionResult) { ActionResult.SUCCESS -> "已完成"; ActionResult.CANCELLED -> "已取消"; ActionResult.BLOCKED -> "被阻止"; ActionResult.TIMEOUT -> "已超时"; else -> "未完成" }
                say(if (before.task.lastAction == null) "目前还没有动作记录。" else "我刚才进行了$actionName，$resultName。${before.task.detail.orEmpty()}")
                SkillResult(ActionResult.SUCCESS, "已读取最近动作记录")
            }
            Skill.Inspect -> {
                // Fact layer over the already-published perception snapshot: no new camera session,
                // no inference. Facts carry their own age, so a stale frame can never be reported as
                // a current observation, and "did not look" stays distinct from "saw nothing".
                // A gimbal, when present, takes one small sweep first so the next frame covers more;
                // that sweep is a physical motion and must pass the motion-state/epoch gate. A refusal
                // cancels only the sweep, never the read-only observation below.
                if (gaze.available()) {
                    val denial = gimbalSweepDenial(guardContext)
                    if (denial == null) runCatching { gaze.sweep() }
                    else journal.record("safety", "SkillGuardDenied", state = "inspect.sweep", result = "BLOCKED", error = denial)
                }
                val state = world.value
                val now = monotonicMs()
                val facts = buildVisualFacts(state.perceptionSnapshot(now), now,
                    previous = lastVisualFacts, detections = state.perception.objects.orEmpty())
                if (facts.observed) lastVisualFacts = facts
                val available = facts.observed && facts.freshness(now) == FactFreshness.FRESH
                val detail = if (!available) "相机观察未知或已过期；没有生成视觉事实"
                    else facts.sceneSummary
                if (!before.task.autonomous) say(detail)
                SkillResult(if (available) ActionResult.SUCCESS else ActionResult.UNAVAILABLE, detail)
            }
            is Skill.GimbalLook -> {
                val deg = Math.toDegrees(skill.yawRad)
                gazeOutcome(skill.id, "云台已受理：转到 ${fmt(deg)}°（左正）") { gaze.lookAtDeg(deg) }
            }
            Skill.GimbalRecenter -> gazeOutcome(skill.id, "云台已受理：回中") { gaze.recenter() }
            Skill.GimbalScan -> {
                if (!scanInFlight.compareAndSet(false, true)) {
                    SkillResult(ActionResult.BLOCKED, "云台环视已在进行中，重复请求未下发")
                } else {
                    try {
                        val outcome = withTimeoutOrNull(GIMBAL_SCAN_TIMEOUT_MS) { gaze.scan() }
                            ?: GazeOutcome.Refused("云台环视超过 ${GIMBAL_SCAN_TIMEOUT_MS / 1000} 秒未完成")
                        outcome.toResult(skill.id, "云台已受理：软限位内环视")
                    } finally { scanInFlight.set(false) }
                }
            }
            is Skill.GimbalTrack -> {
                // 跟踪必须建立在新鲜画面上：过期帧的框不能当作"目标在那里"。
                val now = monotonicMs()
                if (!freshVisualFrame(now)) SkillResult(ActionResult.BLOCKED, "视觉帧不新鲜或相机未运行；跟踪未下发")
                else gazeOutcome(skill.id, "云台已受理：跟随 ${skill.label}") { gaze.track(skill.label) }
            }
            is Skill.ObserveScene -> {
                val observation = withTimeoutOrNull(OBSERVE_SCENE_TIMEOUT_MS) { scene.observe(skill.prompt) }
                    ?: SceneObservation.Refused("场景观测超过 ${OBSERVE_SCENE_TIMEOUT_MS / 1000} 秒未完成")
                when (observation) {
                    is SceneObservation.Described -> SkillResult(ActionResult.SUCCESS, observation.text)
                    is SceneObservation.Refused -> SkillResult(ActionResult.BLOCKED, observation.reason)
                    is SceneObservation.Unavailable -> SkillResult(ActionResult.UNAVAILABLE, observation.reason)
                }
            }
            is Skill.GoTo, is Skill.Approach, is Skill.BackAway, is Skill.RotateTo,
            is Skill.Search, Skill.Explore, is Skill.Follow -> navigation.execute(skill)
        }
    }

    /** 一次云台动作 → 一个技能结果；受理与"机械转完"是两件事，detail 里写清楚。 */
    private suspend fun gazeOutcome(skillId: String, acceptedDetail: String, call: suspend () -> GazeOutcome): SkillResult =
        call().toResult(skillId, acceptedDetail)

    private fun GazeOutcome.toResult(skillId: String, acceptedDetail: String): SkillResult {
        val code = when (this) {
            is GazeOutcome.Accepted -> "ACCEPTED"
            is GazeOutcome.Refused -> "REFUSED"
            is GazeOutcome.Unavailable -> "UNAVAILABLE"
        }
        val why = when (this) {
            is GazeOutcome.Accepted -> null
            is GazeOutcome.Refused -> reason
            is GazeOutcome.Unavailable -> reason
        }
        journal.record("gimbal", "GazeCommand", state = "$skillId:$code", result = code, error = why)
        return when (this) {
            is GazeOutcome.Accepted -> SkillResult(ActionResult.SUCCESS, acceptedDetail)
            is GazeOutcome.Refused -> SkillResult(ActionResult.BLOCKED, why.orEmpty())
            is GazeOutcome.Unavailable -> SkillResult(ActionResult.UNAVAILABLE, why.orEmpty())
        }
    }

    /** 与 `RobotRuntime.controlSnapshot` 同一条新鲜度口径：2.2 s 内且相机健康。 */
    private fun freshVisualFrame(now: Long): Boolean {
        val p = world.value.perception
        val at = p.lastFrameAtMs ?: return false
        return p.cameraRunning && p.cameraHealthy != false && p.cameraAvailable != false &&
            at in 0..now && now - at <= 2_200
    }

    private fun fmt(value: Double): String = String.format(Locale.ROOT, "%.1f", value)

    private suspend fun rotate(body: BodyService, angle: Double): SkillResult {
        val result = withTimeoutOrNull(15_000) { body.rotate(angle) } ?: ActionResult.TIMEOUT
        return SkillResult(result, if (result == ActionResult.SUCCESS) "模拟机身旋转已完成" else "模拟旋转：$result")
    }

    /**
     * `look_direction`：云台 READY/DONE 时走云台（不动底盘），否则无感回退到原有底盘旋转。
     *
     * 云台路径只做「受理」判断：设备自带动作计时器，转满角度自动停并上报，因此这里不在
     * 决策循环里等待机械完成。任何异常都被 `runCatching` 吞掉并回退，绝不向上抛。
     */
    private suspend fun lookByGimbalOrChassis(body: BodyService, angleRad: Double): SkillResult {
        if (gaze.available()) {
            val handled = runCatching { gaze.look(angleRad) }.getOrDefault(false)
            if (handled) return SkillResult(ActionResult.SUCCESS, "云台观察已下发（底盘未动）")
        }
        return rotate(body, angleRad)
    }
    suspend fun say(text: String): Boolean {
        val context = currentCoroutineContext()
        world.update { context.ensureActive(); it.copy(interaction = it.interaction.copy(lastRobotText = text, interactionState = InteractionState.SPEAKING)) }
        journal.record("voice", "RobotResponse", state = text)
        val spoken = voice.speak(text)
        context.ensureActive()
        journal.record("voice", "SpeechOutput", result = if (spoken) "SUCCESS" else "UNAVAILABLE_OR_FAILED")
        world.update { context.ensureActive(); it.copy(interaction = it.interaction.copy(interactionState = InteractionState.IDLE)) }
        return spoken
    }
}
