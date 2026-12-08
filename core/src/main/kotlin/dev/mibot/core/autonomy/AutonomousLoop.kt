package dev.mibot.core.autonomy

/** 规划器看到的一条已执行动作。 */
data class PlanStep(
    val index: Int,
    val tool: String,
    val args: Map<String, Any>,
    val rationale: String,
    val atMs: Long,
)

/** 规划器的只读历史视图：已执行动作 + 闸门拒绝码。 */
data class LoopHistory(
    val actions: List<PlanStep> = emptyList(),
    val rejections: List<GateErrorCode> = emptyList(),
) {
    fun lastActions(count: Int): List<PlanStep> =
        if (count <= 0) emptyList() else actions.takeLast(count)

    fun repeatsOf(tool: String, args: Map<String, Any?> = emptyMap()): Int =
        actions.count { step -> step.tool == tool && step.args == args.mapValues { normalizeArg(it.value) } }

    /**
     * 已发往同一目标点的动作数。坐标是浮点数，不能做精确相等比较：设备快照里同一个前沿
     * 每帧可能差最后几位，`Map ==` 就永远数不到重复，成环检测形同虚设。
     */
    fun repeatsOfPoint(tool: String, xM: Double, yM: Double, toleranceM: Double = 0.05): Int =
        actions.count { step ->
            if (step.tool != tool) return@count false
            val x = (step.args["x"] as? Number)?.toDouble() ?: return@count false
            val y = (step.args["y"] as? Number)?.toDouble() ?: return@count false
            kotlin.math.abs(x - xM) <= toleranceM && kotlin.math.abs(y - yM) <= toleranceM
        }

    private fun normalizeArg(value: Any?): Any? = when (value) {
        is Number -> value.toDouble()
        else -> value
    }
}

/** 规划器输出。只有 [Act] 会进入闸门；[Finish]/[Refuse] 结束循环且不产生动作。 */
sealed interface PlanProposal {
    data class Act(val call: ToolCall, val rationale: String = "") : PlanProposal
    data class Finish(val reason: String = "DONE") : PlanProposal
    data class Refuse(val reason: String) : PlanProposal
}

/** Sense：产出一个不可变环境快照。 */
fun interface EnvironmentSource {
    fun sense(atMs: Long): VehicleEnvironmentSnapshot
}

/** Plan：只看快照与历史，不接触执行器。 */
fun interface Planner {
    fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal
}

/** Act：真正下发执行意图的那一层。它仍须走运行时既有的 STOP/看门狗/ARM/租约。 */
fun interface ActionExecutor {
    fun execute(intent: ExecutionIntent): ExecutionReceipt
}

data class ExecutionReceipt(
    val ok: Boolean,
    val detail: String = "",
    val atMs: Long = 0L,
)

/** 控制权状态；由运行时/人工写入，循环只读。 */
data class LoopControlState(
    val armed: Boolean?,
    val manualOverride: Boolean = false,
    val stopLatched: Boolean = false,
    val deadlineMs: Long? = null,
)

fun interface LoopControl {
    fun control(atMs: Long): LoopControlState
}

fun interface LoopClock {
    fun nowMs(): Long
}

object SystemLoopClock : LoopClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

data class AutonomousLoopConfig(
    /** 一次任务最多执行多少个动作（不含回滚 STOP）。 */
    val maxSteps: Int = 20,
    /** 连续多少个动作后环境签名仍无变化就判定停滞。 */
    val stallSteps: Int = 3,
    /** 循环接受的环境快照最大年龄（毫秒）。 */
    val maxSenseAgeMs: Long = 2_000L,
    /**
     * 闸门拒绝多少次才结束循环。单次拒绝只是一条反馈：规划器需要在 [LoopHistory.rejections]
     * 里看到它并换一个动作，所以不能第一次拒绝就退出（那会让 rejections 历史永远是空的）。
     */
    val maxRejections: Int = 3,
    /** 失败/中止时的回滚工具；仍必须经过闸门。 */
    val rollbackTool: String = ActionToolRegistry.STOP,
) {
    init {
        require(maxSteps >= 1) { "maxSteps 必须 ≥ 1" }
        require(stallSteps >= 1) { "stallSteps 必须 ≥ 1" }
        require(maxSenseAgeMs > 0L) { "maxSenseAgeMs 必须为正" }
        require(maxRejections >= 1) { "maxRejections 必须 ≥ 1" }
    }
}

enum class LoopOutcome {
    /** 规划器主动结束。 */
    COMPLETED,
    /** 规划器明确拒绝继续（没有可行计划）。 */
    PLANNER_REFUSED,
    /** 达到动作上限。 */
    STEP_LIMIT,
    /** 环境签名连续无变化。 */
    STALLED,
    /** 人工接管，循环让出控制权。 */
    MANUAL_TAKEOVER,
    /** STOP 已锁存。 */
    STOP_LATCHED,
    /** 闸门拒绝；理由见 [LoopReport.reason] 与步迹。 */
    GATE_REJECTED,
    /** 规划器抛异常。 */
    PLANNER_ERROR,
    /** 感知链路抛异常。 */
    SENSE_ERROR,
    /** 环境快照过期或时间倒流。 */
    SENSE_STALE,
    /** 执行器失败或抛异常。 */
    EXECUTOR_FAILED,
}

data class StepTrace(
    val index: Int,
    val atMs: Long,
    val signature: String,
    val proposal: String,
    /** `ALLOW:<tool>` 或 `REJECT:<code>`。 */
    val gate: String,
    val gateCode: GateErrorCode? = null,
    val intent: ExecutionIntent? = null,
    val receipt: ExecutionReceipt? = null,
    val stallCount: Int = 0,
)

data class LoopReport(
    val outcome: LoopOutcome,
    val reason: String,
    val steps: List<StepTrace>,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val observations: Int,
    /** 回滚 STOP 的回执；没有尝试回滚时为 null。 */
    val rollback: ExecutionReceipt? = null,
    /** 回滚被闸门拒绝或执行失败时的说明。 */
    val rollbackNote: String? = null,
)

/**
 * 端侧自主循环骨架：Sense → Plan → Act → Observe。
 *
 * - **Sense**：`environment.sense(now)`；每一步的 sense 也是上一步 act 之后的 Observe。
 * - **Plan**：`planner.plan(snapshot, history)`，规划器通过接口注入（本轮用 Mock/回放）。
 * - **Act**：只走 [SafetyGate]，绝不绕过；闸门拒绝不产生任何执行调用。
 * - **中止**：人工接管优先于一切；STOP 锁存、步数上限、停滞、执行失败都会结束任务；
 *   已执行过动作后中止会尝试一次回滚 STOP（同样经过闸门）。
 *
 * 本类**不直接写 PWM/H 桥**，也不持有 ESP/串口；所有执行都交给注入的 [ActionExecutor]，
 * 运行时原有的 STOP / watchdog / 租约 / ARM 控制身份仍然生效。
 */
class AutonomousLoop(
    private val environment: EnvironmentSource,
    private val planner: Planner,
    private val gate: SafetyGate,
    private val executor: ActionExecutor,
    private val control: LoopControl,
    private val clock: LoopClock = SystemLoopClock,
    private val config: AutonomousLoopConfig = AutonomousLoopConfig(),
) {
    fun run(): LoopReport {
        val startedAt = clock.nowMs()
        val steps = mutableListOf<StepTrace>()
        val actions = mutableListOf<PlanStep>()
        val rejections = mutableListOf<GateErrorCode>()
        val history = LoopHistory(actions, rejections)
        var previousSignature: String? = null
        var stallCount = 0
        var observations = 0
        var lastSnapshot: VehicleEnvironmentSnapshot? = null

        fun anythingExecuted(): Boolean = steps.any { it.intent != null }

        fun rollback(nowMs: Long, state: LoopControlState): Pair<ExecutionReceipt?, String?> {
            val decision = gate.evaluate(
                ToolCall(config.rollbackTool),
                GateContext(
                    nowMs = nowMs,
                    armed = state.armed,
                    manualOverride = state.manualOverride,
                    stopLatched = state.stopLatched,
                    deadlineMs = state.deadlineMs,
                    snapshot = lastSnapshot,
                ),
            )
            return when (decision) {
                is GateDecision.Reject -> null to "ROLLBACK_REFUSED:${decision.code}"
                is GateDecision.Allow -> {
                    val receipt = try {
                        executor.execute(decision.intent)
                    } catch (e: Exception) {
                        ExecutionReceipt(false, "回滚异常：${e.message}", nowMs)
                    }
                    if (receipt.ok) receipt to null else receipt to "ROLLBACK_FAILED:${receipt.detail}"
                }
            }
        }

        fun finish(
            outcome: LoopOutcome,
            reason: String,
            mayRollback: Boolean,
            controlState: LoopControlState,
        ): LoopReport {
            val shouldRollback = mayRollback && anythingExecuted()
            val (receipt, note) = if (shouldRollback) rollback(clock.nowMs(), controlState) else null to null
            return LoopReport(
                outcome = outcome,
                reason = reason,
                steps = steps.toList(),
                startedAtMs = startedAt,
                endedAtMs = clock.nowMs(),
                observations = observations,
                rollback = receipt,
                rollbackNote = note,
            )
        }

        while (true) {
            val now = clock.nowMs()
            val controlState = control.control(now)
            if (controlState.manualOverride) {
                return finish(LoopOutcome.MANUAL_TAKEOVER, "人工接管，AI 循环让出控制权", false, controlState)
            }
            if (controlState.stopLatched) {
                return finish(LoopOutcome.STOP_LATCHED, "STOP 已锁存，循环停止", false, controlState)
            }
            if (actions.size >= config.maxSteps) {
                return finish(LoopOutcome.STEP_LIMIT, "达到动作上限 ${config.maxSteps}", true, controlState)
            }

            val snapshot = try {
                environment.sense(now)
            } catch (e: Exception) {
                return finish(LoopOutcome.SENSE_ERROR, "感知异常：${e.message}", true, controlState)
            }
            lastSnapshot = snapshot
            val age = now - snapshot.capturedAtMs
            if (age < 0L || age > config.maxSenseAgeMs) {
                return finish(LoopOutcome.SENSE_STALE, "环境快照过期（age=$age ms）", true, controlState)
            }
            observations++

            val signature = progressSignature(snapshot)
            if (signature == previousSignature) stallCount++ else {
                stallCount = 0
                previousSignature = signature
            }
            if (stallCount >= config.stallSteps) {
                return finish(LoopOutcome.STALLED, "环境连续 $stallCount 步无变化，判定停滞", true, controlState)
            }

            val proposal = try {
                planner.plan(snapshot, LoopHistory(actions.toList(), rejections.toList()))
            } catch (e: Exception) {
                return finish(LoopOutcome.PLANNER_ERROR, "规划器异常：${e.message}", true, controlState)
            }

            when (proposal) {
                is PlanProposal.Finish -> return finish(
                    LoopOutcome.COMPLETED, "规划器结束：${proposal.reason}", false, controlState,
                )
                is PlanProposal.Refuse -> return finish(
                    LoopOutcome.PLANNER_REFUSED, "规划器拒绝继续：${proposal.reason}", true, controlState,
                )
                is PlanProposal.Act -> {
                    // Act 边界再次读取控制权：规划耗时内发生的人工接管必须即时生效。
                    val actControl = control.control(clock.nowMs())
                    if (actControl.manualOverride) {
                        return finish(LoopOutcome.MANUAL_TAKEOVER, "执行前检测到人工接管", false, actControl)
                    }
                    if (actControl.stopLatched) {
                        return finish(LoopOutcome.STOP_LATCHED, "执行前检测到 STOP 锁存", false, actControl)
                    }
                    // 规划可能比快照有效期长得多（云端推理是秒级）。这时不能用旧快照去撞闸门的
                    // ENVIRONMENT_STALE，也不要中止整个循环：执行前重新 Sense 一次，用新鲜快照过闸。
                    var actNow = clock.nowMs()
                    var gateSnapshot = snapshot
                    if (actNow - gateSnapshot.capturedAtMs !in 0..config.maxSenseAgeMs) {
                        gateSnapshot = try {
                            environment.sense(actNow)
                        } catch (e: Exception) {
                            return finish(LoopOutcome.SENSE_ERROR, "感知异常：${e.message}", true, actControl)
                        }
                        lastSnapshot = gateSnapshot
                        actNow = clock.nowMs()
                        val freshAge = actNow - gateSnapshot.capturedAtMs
                        if (freshAge < 0L || freshAge > config.maxSenseAgeMs) {
                            return finish(LoopOutcome.SENSE_STALE, "执行前环境快照仍过期（age=$freshAge ms）", true, actControl)
                        }
                    }
                    val decision = gate.evaluate(
                        proposal.call,
                        GateContext(
                            nowMs = actNow,
                            armed = actControl.armed,
                            manualOverride = actControl.manualOverride,
                            stopLatched = actControl.stopLatched,
                            deadlineMs = actControl.deadlineMs,
                            snapshot = gateSnapshot,
                        ),
                    )
                    when (decision) {
                        is GateDecision.Reject -> {
                            rejections += decision.code
                            steps += StepTrace(
                                index = actions.size,
                                atMs = actNow,
                                signature = signature,
                                proposal = "ACT:${proposal.call.tool}${rationaleSuffix(proposal.rationale)}",
                                gate = "REJECT:${decision.code}",
                                gateCode = decision.code,
                                stallCount = stallCount,
                            )
                            // 闸门拒绝分两类：规划器能改的（未知工具、参数错、目标越界）作为反馈写进
                            // 历史，让它下一步换动作；控制权/时钟/锁存/授权/过期帧类拒绝是终态，
                            // 再规划也没有可执行的动作，立即结束。
                            if (!decision.code.isPlannerFixable() ||
                                rejections.size >= config.maxRejections) {
                                return finish(
                                    LoopOutcome.GATE_REJECTED,
                                    "闸门拒绝 ${proposal.call.tool}：${decision.code}（${decision.detail}）",
                                    true,
                                    actControl,
                                )
                            }
                            continue
                        }
                        is GateDecision.Allow -> {
                            val receipt = try {
                                executor.execute(decision.intent)
                            } catch (e: Exception) {
                                ExecutionReceipt(false, "执行异常：${e.message}", actNow)
                            }
                            steps += StepTrace(
                                index = actions.size,
                                atMs = actNow,
                                signature = signature,
                                proposal = "ACT:${proposal.call.tool}${rationaleSuffix(proposal.rationale)}",
                                gate = "ALLOW:${proposal.call.tool}",
                                intent = decision.intent,
                                receipt = receipt,
                                stallCount = stallCount,
                            )
                            if (!receipt.ok) {
                                return finish(
                                    LoopOutcome.EXECUTOR_FAILED,
                                    "执行失败：${receipt.detail}",
                                    true,
                                    actControl,
                                )
                            }
                            actions += PlanStep(
                                index = actions.size,
                                tool = proposal.call.tool,
                                args = decision.intent.args,
                                rationale = proposal.rationale,
                                atMs = actNow,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun rationaleSuffix(rationale: String): String =
        if (rationale.isBlank()) "" else " ($rationale)"
}

/**
 * 闸门拒绝是否还能靠「换一个提案」补救。
 *
 * 未知工具、禁止自主调用、参数不合法、目标越界都是规划器写错了，下一次提案可以改对；
 * 把它们结束在第一次拒绝，[LoopHistory.rejections] 就永远是空的，规划器没有任何反馈可用。
 * 时钟非法、人工接管、STOP 锁存、授权状态、截止时间、过期帧这些拒绝是终态：环境/控制权不改变时
 * 再提任何动作都会被同样拒绝，应立即结束而不是空转。
 */
internal fun GateErrorCode.isPlannerFixable(): Boolean = when (this) {
    GateErrorCode.UNKNOWN_TOOL,
    GateErrorCode.FORBIDDEN_AUTONOMOUS,
    GateErrorCode.PARAM_MISSING,
    GateErrorCode.PARAM_UNKNOWN,
    GateErrorCode.PARAM_TYPE,
    GateErrorCode.PARAM_OUT_OF_RANGE,
    GateErrorCode.PARAM_STRING_TOO_LONG,
    GateErrorCode.PARAM_VALUE_NOT_ALLOWED,
    GateErrorCode.GOAL_OUT_OF_BOUNDS,
    GateErrorCode.INVALID_TARGET,
    -> true
    GateErrorCode.CLOCK_INVALID,
    GateErrorCode.MANUAL_OVERRIDE,
    GateErrorCode.DEADLINE_EXPIRED,
    GateErrorCode.ARM_STATE_UNKNOWN,
    GateErrorCode.NOT_ARMED,
    GateErrorCode.STOP_LATCHED,
    GateErrorCode.ENVIRONMENT_MISSING,
    GateErrorCode.ENVIRONMENT_STALE,
    -> false
}

/**
 * 环境进度签名：用于停滞检测。**不含时间戳**，并把位姿量化（5 cm / 5°）、
 * 覆盖率量化到 1%，这样「重放了同一帧」与「真的没动」才会被判为同一状态。
 */
internal fun progressSignature(snapshot: VehicleEnvironmentSnapshot): String {
    val chassis = snapshot.chassis
    val map = snapshot.map
    fun q(value: Double, step: Double): Long = Math.round(value / step)
    val pose = chassis.pose?.let {
        "${q(it.xM, 0.05)}:${q(it.yM, 0.05)}:${q(it.yawRad, Math.PI / 36.0)}"
    } ?: "-"
    val frontier = map.frontierTarget?.let { "${q(it.xM, 0.05)}:${q(it.yM, 0.05)}" } ?: "-"
    return buildString {
        append(chassis.motionState ?: "?")
        append('|').append(pose)
        append('|').append(map.status ?: "?")
        append('|').append(map.pathWaypoints ?: -1)
        append('|').append(frontier)
        append('|').append(map.observedPct ?: -1.0)
        append('|').append(chassis.stopLatched ?: "?")
    }
}
