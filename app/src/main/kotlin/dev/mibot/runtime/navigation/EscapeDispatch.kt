package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import kotlin.math.abs

/**
 * S3：单步派发与轮询对账器（纯决策，不含 IO、时钟、网络、电机）。
 *
 * 只负责“一条已经规划好的单步有限目标”从派发到终态的全过程判定：
 * - 一条命令永远只有 **一个** 目标（`MOVE` / `ROT` / `ARC`），goalId 由 S4 规划时分配，
 *   本类不重新编号、不合并成 `TASK`、不递增 id；
 * - 受理是同步返回的（规格 §6）：`ACCEPTED` 才进入轮询；`UNKNOWN` 先按 id 对账，
 *   对账证明“不存在”后才允许重提，且全程最多重提 [ESCAPE_MAX_RESUBMITS] 次；
 * - 进度/终态只靠轮询 `GET /api/goal?id=N`（规格 §6）；本类不读时钟，`nowMs` 由调用方传入；
 * - 规格 `EvidenceGatePass` 的“下发前 / 发令前二次”落在 [EscapeDispatch.begin]：调用方必须显式
 *   传入刚刚复核过的证据门结论，否则一步也不派发（[EscapeStepEnd.NotDispatched]）；
 * - T7 方案 A（规格文末第 5 项）：断链时**不发下一步、不重发、不假定已停**。当前短微步由固件
 *   的 600 ms 雷达守卫与目标自身截止兜底；App 侧在截止到点后只补一条 STOP，若链路仍断则记
 *   `stopPending`，重连后先 STOP 再做任何新事；
 * - HEARTBEAT 不参与本类：有限目标不是租约，会话超时/断链都不构成“停止目标”的理由，
 *   也不存在任何“续约”动作可以延长 [EscapeDispatchState.deadlineAtMs]。
 *
 * 终态 reason 只映射固件 `Safety.h` / `YawControl.h` 实有的字符串（规格 §7）；守卫拦截在固件里
 * 是 `latchStop("GUARD_VETO")` → `haltAll()` → 目标 reason 记为 `STOPPED`（待查项 2 的结论），
 * 因此本类把 `STOPPED` 交给 S5 结合 ESTOP 锁存一起判定。
 */

/** 沿用 `VisionAutonomyController.perform` 的 350 ms 轮询节奏；未按脱困单独标定。 */
const val ESCAPE_POLL_INTERVAL_MS = 350L

/** 沿用 `VisionEspTransport.reconcilePending` 的 2 s “未找到”宽限；未按脱困单独标定。 */
const val ESCAPE_RECONCILE_GRACE_MS = 2_000L

/** 固件 `FM1828ObstacleGuard.h` 的 `kLowPwmCap`；T7 的低 PWM 单步必须不超过它。 */
const val ESCAPE_FIRMWARE_LOW_PWM_CAP = 140

/** 规格 §6：提交超时后先对账，最多重提 1 次。这是规格上限，不是待标定值。 */
const val ESCAPE_MAX_RESUBMITS = 1

/** 固件 `Safety.h` 的 `GOAL_LEASE_MIN_MS` / `GOAL_LEASE_MAX_MS`，用于校验相对截止。 */
const val ESCAPE_FIRMWARE_GOAL_MIN_MS = 1_500L
const val ESCAPE_FIRMWARE_GOAL_MAX_MS = 600_000L

/**
 * 派发/对账节奏。三个值都来自既有代码或规格上限，未按脱困实车标定；
 * S6 之后只能改这里的具名常量，不能把数值散落到判定逻辑里。
 */
data class EscapeDispatchPolicy(
    val pollIntervalMs: Long = ESCAPE_POLL_INTERVAL_MS,
    val reconcileGraceMs: Long = ESCAPE_RECONCILE_GRACE_MS,
    val maxResubmits: Int = ESCAPE_MAX_RESUBMITS,
) {
    /** 返回 null 表示合法，否则是给调用方看的中文原因；不抛异常。 */
    fun invalidReason(): String? {
        if (pollIntervalMs <= 0L) return "轮询周期必须为正"
        if (reconcileGraceMs < 0L) return "对账宽限不能为负"
        if (maxResubmits !in 0..ESCAPE_MAX_RESUBMITS) {
            return "重提上限必须在 0..$ESCAPE_MAX_RESUBMITS（规格 §6 最多 1 次）"
        }
        return null
    }
}

/** 派发瞬间从 ESP 状态帧读到的围栏；重提前必须与它一致。 */
data class EscapeFence(val boot: Long, val stopCounter: Long?) {
    val valid: Boolean get() = boot > 0L && (stopCounter == null || stopCounter >= 0L)
}

/** 提交回执。与 `EspTaskSubmissionState` 一一对应，但不依赖 runtime.esp 包，便于纯单测。 */
enum class EscapeSubmitOutcome { ACCEPTED, REJECTED, UNKNOWN }

/**
 * 一次提交的同步结果。[boot] 是回执自带的启动标识，用于发现“提交途中 ESP 重启”；
 * [reason] 原样保留固件字符串，不做翻译。
 */
data class EscapeSubmitReport(
    val outcome: EscapeSubmitOutcome,
    val boot: Long?,
    val reason: String,
)

/**
 * 一次 `GET /api/goal?id=N` 的已映射结果。传输层（`EspWifiClient.readFiniteGoalById` /
 * `VisionEspTransport.readGoalById`）负责 JSON 解析；本类不接触 JSON。
 *
 * - `found=false`：固件明确回答“没有这个 id”；
 * - `running=true`：`state == "RUNNING"`；
 * - `finished=true`：`state == "FINISHED"`，此时 [success] 与 [reason] 才有意义。
 */
data class EscapeGoalStatus(
    val boot: Long?,
    val id: Int,
    val found: Boolean,
    val running: Boolean,
    val finished: Boolean,
    val success: Boolean? = null,
    val reason: String? = null,
) {
    /** 结构是否自洽：id 为正、RUNNING/FINISHED 不同时成立、found 的终态必须带状态。 */
    val wellFormed: Boolean
        get() = id > 0 && !(running && finished) &&
            (!found || running || finished) &&
            (running || !finished || success != null)

    companion object {
        /** 供传输层使用：把 `state` 字符串折成三态，避免每个调用点各写一遍。 */
        fun of(
            boot: Long?,
            id: Int,
            found: Boolean,
            state: String?,
            success: Boolean?,
            reason: String?,
        ): EscapeGoalStatus = EscapeGoalStatus(
            boot = boot,
            id = id,
            found = found,
            running = found && state == "RUNNING",
            finished = found && state == "FINISHED",
            success = success,
            reason = reason,
        )
    }
}

/** 固件实际会写进 `GoalResult.reason` 的终态枚举（规格 §7 的 9 项 + 代码实证补充）。 */
enum class EscapeGoalReason(val wire: String) {
    ARC_DONE("ARC_DONE"),
    ARC_SHORT("ARC_SHORT"),
    RUN_DONE("RUN_DONE"),
    RUN_SHORT("RUN_SHORT"),
    TURN_DONE("TURN_DONE"),
    /** `YawControl.h` 实有；规格 §7 未列，但现有视觉导航已按“转到位但差容差”处理。 */
    TURN_SHORT("TURN_SHORT"),
    STOPPED("STOPPED"),
    GOAL_EXPIRED("GOAL_EXPIRED"),
    IMU_LOST("IMU_LOST"),
    DRIVE_PREEMPT("DRIVE_PREEMPT"),
    /** `Safety.h` 的 `cancelGoal("CANCELGOAL")` 与显式抢占路径实有。 */
    GOAL_CANCELLED("GOAL_CANCELLED"),
    MANUAL_PREEMPT("MANUAL_PREEMPT"),
    UNKNOWN("UNKNOWN"),
    ;

    companion object {
        /** 大小写敏感、整词匹配；未知字符串折成 [UNKNOWN]，绝不猜成成功。 */
        fun fromWire(raw: String?): EscapeGoalReason =
            values().firstOrNull { it.wire == raw } ?: UNKNOWN
    }
}

/**
 * 固件**拒绝受理**时的回执码（`/api/motion` 的 `result`，以及 App 提交层自己的拒绝原因）。
 * 与终态 reason 分开：拒绝表示“没有开始动作”，不是一条已完成的目标。
 */
enum class EscapeRejectCode(val wire: String) {
    ESTOP_LATCHED("ESTOP_LATCHED"),
    TARGET_ACTIVE("TARGET_ACTIVE"),
    OWNER_DRIVING("OWNER_DRIVING"),
    DISABLED("DISABLED"),
    HARDWARE_FAULT("HARDWARE_FAULT"),
    IMU_UNAVAILABLE("IMU_UNAVAILABLE"),
    GOAL_REJECTED("GOAL_REJECTED"),
    GOAL_ID_CONFLICT("GOAL_ID_CONFLICT"),
    MANUAL_CONTROL_ACTIVE("MANUAL_CONTROL_ACTIVE"),
    STOP_UNCONFIRMED("STOP_UNCONFIRMED"),
    TASK_BUSY("TASK_BUSY"),
    NOT_READY_OR_PENDING("NOT_READY_OR_PENDING"),
    INVALID_COMMAND("INVALID_COMMAND"),
    BOOT_CHANGED("BOOT_CHANGED"),
    UNKNOWN("UNKNOWN"),
    ;

    companion object {
        fun fromWire(raw: String?): EscapeRejectCode =
            values().firstOrNull { it.wire == raw } ?: UNKNOWN
    }
}

/** 一条单步的终局。S5 只消费这个分类，不直接解析字符串。 */
sealed interface EscapeStepEnd {
    /** 固件判定到位（TURN_DONE / RUN_DONE / ARC_DONE）。 */
    data class Done(val reason: EscapeGoalReason) : EscapeStepEnd

    /** 已动作但差容差（*_SHORT）；允许停稳后用新扫描重新规划，不当作会话失败。 */
    data class Short(val reason: EscapeGoalReason) : EscapeStepEnd

    /** 由固件侧原因中止（STOPPED / GOAL_EXPIRED / IMU_LOST）。 */
    data class Aborted(val reason: EscapeGoalReason) : EscapeStepEnd

    /** 被人工/其他控制端抢占，不锁存、松手不恢复。 */
    data class Cancelled(val reason: EscapeGoalReason) : EscapeStepEnd

    /**
     * 根本没有派发（下发前的证据门/围栏不通过）。没有任何运动发生，
     * 因此不能当作打滑或失败锁存；S5 会退回 `ESC_EVIDENCE_WAIT`。
     */
    data class NotDispatched(val detail: String) : EscapeStepEnd

    /** 固件或提交层明确拒绝受理。 */
    data class Refused(val code: EscapeRejectCode, val raw: String) : EscapeStepEnd

    /** App 侧无法确认终态（超时、断链、对账失败、响应自相矛盾）。 */
    data class Unconfirmed(val detail: String) : EscapeStepEnd
}

/** 单条命令在 App 侧的生命周期。 */
enum class EscapeDispatchPhase { READY, AWAIT_ACK, POLL, RECONCILE, TERMINAL }

/**
 * 一条单步的派发状态。除 [goalId] / [command] 外全部可变字段只在 [EscapeDispatch] 内部推进；
 * 调用方只读，不自行改 phase（否则会出现“重发但没对账”的路径）。
 *
 * [deadlineMsAfterDispatch] 来自 S4（`EscapePlannedStep.deadlineMsAfterDispatch`），是相对量；
 * [deadlineAtMs] 只在真正派发（[EscapeDispatch.begin]）时按当时时钟算出，重提**不延长**它。
 */
data class EscapeDispatchState(
    val phase: EscapeDispatchPhase,
    val goalId: Int,
    val command: String,
    val budgetMs: Long,
    val deadlineMsAfterDispatch: Long,
    val boot: Long = -1L,
    val stopCounter: Long? = null,
    val dispatchedAtMs: Long = -1L,
    val deadlineAtMs: Long = -1L,
    val submitAttempts: Int = 0,
    val resubmits: Int = 0,
    val linkLost: Boolean = false,
    val stopPending: Boolean = false,
    val lastPollAtMs: Long = -1L,
    /** 最近一次对账明确回答“不存在”的时刻；-1 表示当前没有待重提的空缺。 */
    val absenceAtMs: Long = -1L,
)

/** 轮询/派发事件。所有时间都由调用方带入，本类不读时钟。 */
sealed interface EscapeDispatchEvent {
    /** 同步提交回执。 */
    data class SubmitReported(val report: EscapeSubmitReport) : EscapeDispatchEvent

    /** `GET /api/goal?id=N` 已映射结果；null 表示本次读取失败（超时/断链/格式坏）。 */
    data class Polled(val status: EscapeGoalStatus?) : EscapeDispatchEvent

    /** 链路消失。不产生动作：不重发、不假定已停、不发第二步。 */
    data object LinkLost : EscapeDispatchEvent

    /** 链路恢复。立即按原 goalId 对账，绝不重发。 */
    data object LinkRestored : EscapeDispatchEvent

    /**
     * 周期节拍。[fence] 是当前 ESP 状态帧的 boot/stopCounter；只有对账阶段需要它来判断
     * “重提前围栏有没有变”，其他阶段可为 null。
     */
    data class Tick(val fence: EscapeFence? = null) : EscapeDispatchEvent
}

/** 派发器要求调用方执行的下一件事。同一时刻最多一条。 */
sealed interface EscapeDispatchAction {
    /**
     * 提交命令，且**只提交一次**。[resubmit] 为 true 表示这是对账证明不存在后的唯一一次重提，
     * 必须复用同一个 [goalId]（固件 `findGoal` 4 槽幂等）。
     */
    data class Submit(
        val goalId: Int,
        val command: String,
        val boot: Long,
        val stopCounter: Long?,
        val resubmit: Boolean,
    ) : EscapeDispatchAction

    /** 按 id 读一次 `GET /api/goal?id=N`。 */
    data class Poll(val goalId: Int) : EscapeDispatchAction

    /** 结束本条单步。[stopNow] 表示调用方必须立刻发 STOP；[stopOnReconnect] 表示链路断，重连后先补 STOP。 */
    data class Finish(
        val end: EscapeStepEnd,
        val stopNow: Boolean,
        val stopOnReconnect: Boolean,
    ) : EscapeDispatchAction
}

data class EscapeDispatchDecision(
    val state: EscapeDispatchState,
    val action: EscapeDispatchAction?,
)

/**
 * S3 唯一入口。除 [prepare] / [begin] 外的函数都是“同一输入同一输出”的纯判定。
 */
object EscapeDispatch {

    /**
     * 由 S4 的单步计划构造初始状态。拒绝：
     * - 非正 goalId（固件只接受正整数，且 0 是“没有目标”的哨兵）；
     * - 相对截止超出固件 `GOAL_LEASE_MIN_MS..GOAL_LEASE_MAX_MS`；
     * - 多段命令（本类只做单步，绝不生成 `TASK`）；
     * - PWM 超过固件 `kLowPwmCap`（T7 的低 PWM 约束）。
     *
     * 返回 null 表示这条计划不能派发；调用方应把它当作“规划器给了非法步”记录，不应自行修补。
     */
    fun prepare(step: EscapePlannedStep): EscapeDispatchState? {
        if (step.goalId <= 0) return null
        if (step.deadlineMsAfterDispatch !in ESCAPE_FIRMWARE_GOAL_MIN_MS..ESCAPE_FIRMWARE_GOAL_MAX_MS) {
            return null
        }
        if (!withinLowPwmCap(step.step)) return null
        val command = EspFiniteGoal.encode(step.goalId, listOf(step.step)) ?: return null
        if (command.startsWith("TASK")) return null
        return EscapeDispatchState(
            phase = EscapeDispatchPhase.READY,
            goalId = step.goalId,
            command = command,
            budgetMs = step.budgetMs,
            deadlineMsAfterDispatch = step.deadlineMsAfterDispatch,
        )
    }

    /**
     * 真正派发：固定围栏、记录派发时刻与绝对截止，然后要求调用方提交一次。
     * 重复调用（phase 已离开 READY）不产生动作，避免第二次提交。
     *
     * [evidenceGatePassed] 是规格 `EvidenceGatePass` 的“下发前 / 发令前二次”两个调用点：
     * 调用方必须在派发这一刻刚跑过 S2 的融合证据门（`EscapeFusionResult.Ready`）并确认
     * 链路、状态帧、帧序与 `D_min` 都仍成立。没有显式传 `true` 时不派发任何运动。
     */
    fun begin(
        state: EscapeDispatchState,
        fence: EscapeFence,
        nowMs: Long,
        evidenceGatePassed: Boolean,
    ): EscapeDispatchDecision {
        if (state.phase != EscapeDispatchPhase.READY || nowMs < 0L) {
            return EscapeDispatchDecision(state, null)
        }
        if (!evidenceGatePassed) {
            return finish(
                state,
                EscapeStepEnd.NotDispatched("下发前证据门未通过，未派发"),
                stopRequired = false,
            )
        }
        if (!fence.valid) {
            return finish(
                state = state,
                end = EscapeStepEnd.NotDispatched("派发围栏无效（boot=${fence.boot}）"),
                stopRequired = false,
            )
        }
        val next = state.copy(
            phase = EscapeDispatchPhase.AWAIT_ACK,
            boot = fence.boot,
            stopCounter = fence.stopCounter,
            dispatchedAtMs = nowMs,
            deadlineAtMs = nowMs + state.deadlineMsAfterDispatch,
            submitAttempts = 1,
            linkLost = false,
        )
        return EscapeDispatchDecision(
            next,
            EscapeDispatchAction.Submit(
                goalId = next.goalId,
                command = next.command,
                boot = fence.boot,
                stopCounter = fence.stopCounter,
                resubmit = false,
            ),
        )
    }

    fun decide(
        state: EscapeDispatchState,
        event: EscapeDispatchEvent,
        nowMs: Long,
        policy: EscapeDispatchPolicy = EscapeDispatchPolicy(),
    ): EscapeDispatchDecision {
        if (state.phase == EscapeDispatchPhase.TERMINAL) {
            return EscapeDispatchDecision(state, null)
        }
        policy.invalidReason()?.let {
            return finish(state, EscapeStepEnd.Unconfirmed("派发策略非法：$it"), stopRequired = true)
        }
        if (nowMs < 0L) {
            return finish(state, EscapeStepEnd.Unconfirmed("时钟无效"), stopRequired = true)
        }
        // 截止是硬门，先于任何事件处理：到点即结束本条，不再等回执。重提不会延长它。
        if (state.phase != EscapeDispatchPhase.READY &&
            state.deadlineAtMs >= 0L &&
            nowMs >= state.deadlineAtMs
        ) {
            return finish(
                state,
                EscapeStepEnd.Unconfirmed("单步截止 ${state.deadlineAtMs} ms，结果未确认"),
                stopRequired = true,
            )
        }
        return when (state.phase) {
            EscapeDispatchPhase.READY -> EscapeDispatchDecision(state, null)
            EscapeDispatchPhase.AWAIT_ACK -> onAwaitAck(state, event, nowMs, policy)
            EscapeDispatchPhase.POLL -> onPoll(state, event, nowMs)
            EscapeDispatchPhase.RECONCILE -> onReconcile(state, event, nowMs, policy)
            EscapeDispatchPhase.TERMINAL -> EscapeDispatchDecision(state, null)
        }
    }

    // ---- 各阶段 ----------------------------------------------------------------------------

    private fun onAwaitAck(
        state: EscapeDispatchState,
        event: EscapeDispatchEvent,
        nowMs: Long,
        policy: EscapeDispatchPolicy,
    ): EscapeDispatchDecision = when (event) {
        is EscapeDispatchEvent.SubmitReported -> {
            val report = event.report
            if (report.boot != null && report.boot != state.boot) {
                finish(
                    state,
                    EscapeStepEnd.Unconfirmed(
                        "提交途中 ESP 启动标识变化 ${state.boot}→${report.boot}",
                    ),
                    stopRequired = true,
                )
            } else {
                when (report.outcome) {
                    EscapeSubmitOutcome.ACCEPTED -> EscapeDispatchDecision(
                        state.copy(phase = EscapeDispatchPhase.POLL, linkLost = false),
                        EscapeDispatchAction.Poll(state.goalId),
                    )
                    EscapeSubmitOutcome.REJECTED -> finish(
                        state,
                        EscapeStepEnd.Refused(EscapeRejectCode.fromWire(report.reason), report.reason),
                        stopRequired = false,
                    )
                    // 回执未知：绝不当作“没收到”而重发，先按 id 对账。
                    EscapeSubmitOutcome.UNKNOWN -> EscapeDispatchDecision(
                        state.copy(phase = EscapeDispatchPhase.RECONCILE, linkLost = false),
                        EscapeDispatchAction.Poll(state.goalId),
                    )
                }
            }
        }
        // 还没拿到回执就先读到了状态：等价于“回执未知”，进入对账。
        is EscapeDispatchEvent.Polled -> onReconcile(
            state.copy(phase = EscapeDispatchPhase.RECONCILE, linkLost = false),
            event,
            nowMs,
            policy,
        )
        EscapeDispatchEvent.LinkLost -> EscapeDispatchDecision(state.copy(linkLost = true), null)
        EscapeDispatchEvent.LinkRestored -> EscapeDispatchDecision(
            state.copy(linkLost = false),
            EscapeDispatchAction.Poll(state.goalId),
        )
        is EscapeDispatchEvent.Tick -> EscapeDispatchDecision(state, null)
    }

    private fun onPoll(
        state: EscapeDispatchState,
        event: EscapeDispatchEvent,
        nowMs: Long,
    ): EscapeDispatchDecision = when (event) {
        is EscapeDispatchEvent.Polled -> when (val status = event.status) {
            null -> EscapeDispatchDecision(state.copy(lastPollAtMs = nowMs), null)
            else -> {
                val problem = identityProblem(state, status)
                when {
                    problem != null -> finish(
                        state, EscapeStepEnd.Unconfirmed(problem), stopRequired = true,
                    )
                    !status.found -> finish(
                        state,
                        EscapeStepEnd.Unconfirmed("已受理的目标 ${state.goalId} 按 id 查不到"),
                        stopRequired = true,
                    )
                    status.running -> EscapeDispatchDecision(
                        state.copy(lastPollAtMs = nowMs), null,
                    )
                    else -> finish(state, endFromStatus(status), stopRequired = false)
                }
            }
        }
        is EscapeDispatchEvent.SubmitReported -> EscapeDispatchDecision(
            state.copy(phase = EscapeDispatchPhase.RECONCILE),
            EscapeDispatchAction.Poll(state.goalId),
        )
        EscapeDispatchEvent.LinkLost -> EscapeDispatchDecision(state.copy(linkLost = true), null)
        EscapeDispatchEvent.LinkRestored -> EscapeDispatchDecision(
            state.copy(linkLost = false),
            EscapeDispatchAction.Poll(state.goalId),
        )
        is EscapeDispatchEvent.Tick -> EscapeDispatchDecision(state, null)
    }

    private fun onReconcile(
        state: EscapeDispatchState,
        event: EscapeDispatchEvent,
        nowMs: Long,
        policy: EscapeDispatchPolicy,
    ): EscapeDispatchDecision = when (event) {
        is EscapeDispatchEvent.Polled -> when (val status = event.status) {
            null -> EscapeDispatchDecision(state.copy(lastPollAtMs = nowMs), null)
            else -> {
                val problem = identityProblem(state, status)
                when {
                    problem != null -> finish(
                        state, EscapeStepEnd.Unconfirmed(problem), stopRequired = true,
                    )
                    // 对账证明它其实已经在跑：回到正常轮询。
                    status.running -> EscapeDispatchDecision(
                        state.copy(
                            phase = EscapeDispatchPhase.POLL,
                            lastPollAtMs = nowMs,
                            absenceAtMs = -1L,
                        ),
                        EscapeDispatchAction.Poll(state.goalId),
                    )
                    status.found -> finish(state, endFromStatus(status), stopRequired = false)
                    else -> EscapeDispatchDecision(
                        state.copy(lastPollAtMs = nowMs, absenceAtMs = nowMs),
                        null,
                    )
                }
            }
        }
        is EscapeDispatchEvent.Tick -> {
            val absenceAt = state.absenceAtMs
            val fence = event.fence
            val next = state.copy(
                phase = EscapeDispatchPhase.AWAIT_ACK,
                resubmits = state.resubmits + 1,
                submitAttempts = state.submitAttempts + 1,
                absenceAtMs = -1L,
            )
            when {
                absenceAt < 0L || nowMs - absenceAt < policy.reconcileGraceMs ->
                    EscapeDispatchDecision(state, null)
                fence == null -> finish(
                    state,
                    EscapeStepEnd.Unconfirmed("对账缺少当前围栏，不能重提"),
                    stopRequired = true,
                )
                fence.boot != state.boot || fence.stopCounter != state.stopCounter -> finish(
                    state,
                    EscapeStepEnd.Unconfirmed(
                        "对账期间围栏变化（boot ${state.boot}→${fence.boot}，" +
                            "stop ${state.stopCounter}→${fence.stopCounter}），不重提",
                    ),
                    stopRequired = true,
                )
                state.resubmits >= policy.maxResubmits -> finish(
                    state,
                    EscapeStepEnd.Unconfirmed("对账证明目标不存在，但重提次数已用尽"),
                    stopRequired = false,
                )
                else -> EscapeDispatchDecision(
                    next,
                    EscapeDispatchAction.Submit(
                        goalId = next.goalId,
                        command = next.command,
                        boot = next.boot,
                        stopCounter = next.stopCounter,
                        resubmit = true,
                    ),
                )
            }
        }
        is EscapeDispatchEvent.SubmitReported -> when (event.report.outcome) {
            EscapeSubmitOutcome.ACCEPTED -> EscapeDispatchDecision(
                state.copy(phase = EscapeDispatchPhase.POLL),
                EscapeDispatchAction.Poll(state.goalId),
            )
            EscapeSubmitOutcome.REJECTED -> finish(
                state,
                EscapeStepEnd.Refused(
                    EscapeRejectCode.fromWire(event.report.reason),
                    event.report.reason,
                ),
                stopRequired = false,
            )
            EscapeSubmitOutcome.UNKNOWN -> EscapeDispatchDecision(state, null)
        }
        EscapeDispatchEvent.LinkLost -> EscapeDispatchDecision(state.copy(linkLost = true), null)
        EscapeDispatchEvent.LinkRestored -> EscapeDispatchDecision(
            state.copy(linkLost = false),
            EscapeDispatchAction.Poll(state.goalId),
        )
    }

    // ---- 终态与映射 ------------------------------------------------------------------------

    private fun finish(
        state: EscapeDispatchState,
        end: EscapeStepEnd,
        stopRequired: Boolean,
    ): EscapeDispatchDecision {
        // 链路在，立刻补 STOP；链路断，记账等重连，绝不在这里假装已经停稳。
        val stopOnReconnect = stopRequired && state.linkLost
        val next = state.copy(
            phase = EscapeDispatchPhase.TERMINAL,
            stopPending = state.stopPending || stopOnReconnect,
        )
        return EscapeDispatchDecision(
            next,
            EscapeDispatchAction.Finish(
                end = end,
                stopNow = stopRequired && !state.linkLost,
                stopOnReconnect = stopOnReconnect,
            ),
        )
    }

    /** 身份/结构校验；返回非 null 即必须结束并补 STOP。 */
    private fun identityProblem(state: EscapeDispatchState, status: EscapeGoalStatus): String? {
        if (!status.wellFormed) return "轮询响应结构不自洽（id=${status.id}）"
        val boot = status.boot ?: return "轮询响应缺少 boot，身份无法确认"
        if (boot != state.boot) return "轮询 boot $boot 与派发时 ${state.boot} 不等"
        if (status.id != state.goalId) return "轮询 id ${status.id} 与派发时 ${state.goalId} 不等"
        return null
    }

    /** 固件终态 → S5 分类。`success` 与 `reason` 矛盾时降级为“未确认”，绝不报成功。 */
    internal fun endFromStatus(status: EscapeGoalStatus): EscapeStepEnd {
        val reason = EscapeGoalReason.fromWire(status.reason)
        val base: EscapeStepEnd = when (reason) {
            EscapeGoalReason.TURN_DONE,
            EscapeGoalReason.RUN_DONE,
            EscapeGoalReason.ARC_DONE,
            -> EscapeStepEnd.Done(reason)

            EscapeGoalReason.TURN_SHORT,
            EscapeGoalReason.RUN_SHORT,
            EscapeGoalReason.ARC_SHORT,
            -> EscapeStepEnd.Short(reason)

            EscapeGoalReason.STOPPED,
            EscapeGoalReason.GOAL_EXPIRED,
            EscapeGoalReason.IMU_LOST,
            -> EscapeStepEnd.Aborted(reason)

            EscapeGoalReason.DRIVE_PREEMPT,
            EscapeGoalReason.MANUAL_PREEMPT,
            EscapeGoalReason.GOAL_CANCELLED,
            -> EscapeStepEnd.Cancelled(reason)

            EscapeGoalReason.UNKNOWN -> if (status.success == true) {
                EscapeStepEnd.Done(reason)
            } else {
                EscapeStepEnd.Aborted(reason)
            }
        }
        return when {
            status.success == true && base !is EscapeStepEnd.Done ->
                EscapeStepEnd.Unconfirmed("固件报告 success=true 但 reason=${reason.wire}")
            status.success == false && base is EscapeStepEnd.Done ->
                EscapeStepEnd.Short(reason)
            else -> base
        }
    }

    private fun withinLowPwmCap(step: EspFiniteGoal.Step): Boolean = when (step) {
        is EspFiniteGoal.Step.Move -> step.pwm in 30..ESCAPE_FIRMWARE_LOW_PWM_CAP
        is EspFiniteGoal.Step.Arc -> abs(step.pwm) in 30..ESCAPE_FIRMWARE_LOW_PWM_CAP
        is EspFiniteGoal.Step.Turn -> true
    }
}
