package dev.mibot.runtime.navigation

/**
 * S5：脱困会话状态机、真锁存原因码与开关门禁（纯决策，不含 IO / 时钟 / 网络 / 电机）。
 *
 * 规格定稿（`escape-gemini-final.md`）要求：
 * - 双开关默认全关：[ESCAPE_MANUAL_TRIGGER_ENABLED] / [ESCAPE_AUTO_UPGRADE_ENABLED]，后者挂在
 *   全局自主运动总开关之下；本文件不提供任何运行时改写入口，Gate 0 只做单测/影子日志；
 * - 四级启用门 Gate 0→1→2→3，禁止跳级；每级的真实放行还要 S6/S8 的实车证据，不由代码代替；
 * - 状态机固定为 `ESC_ENTRY_CHECK / ESC_EVIDENCE_WAIT / ESC_SECTOR_PLAN / ESC_SEG_SUBMIT /
 *   ESC_SEG_POLL / ESC_SETTLE_VERIFY / ESC_SUCCEEDED / ESC_CANCELLED / ESC_LATCHED`；
 * - `ESC_CANCELLED` 是遥控抢占：不锁存，松手不恢复；`ESC_LATCHED` 是真锁存，只能由单键
 *   （且操作员确认）解除，解除后停在 `ESC_CANCELLED`，绝不自动续跑；
 * - 锁存原因码只有五个：`EStop / EscapeNoExit / EscapeSlip / EscapeEvidenceLost /
 *   EscapeBudgetExhausted`。
 *
 * 本类只做“状态迁移 + 下一步动作”，不实现 ESC_SETTLE_VERIFY 的完成度公式：该公式在规格转录里
 * 被截断（见规格开头注记），原文复核前不猜测；调用方把已验证的结论以 [EscapeSettleResult]
 * 传入。同理，本类不解析 `EscapeStepEnd` 的线层字段，那是 S3 的职责。
 *
 * 所有数值都集中在 [EscapeSessionSettings]，默认值要么沿用既有代码、要么明确标注占位
 * `TODO(S6 标定)`；在双开关默认 false 的前提下，这些值不会驱动任何真实运动。
 */

/** 规格定稿：手动触发开关，默认 false。 */
const val ESCAPE_MANUAL_TRIGGER_ENABLED = false

/** 规格定稿：自主自动升级开关，默认 false；另需全局自主运动总开关为真。 */
const val ESCAPE_AUTO_UPGRADE_ENABLED = false

/**
 * TODO(S6 标定)：证据等待宽限。
 * 沿用 `VisionAutonomyController` 的 4 s 观测宽限，未按脱困单独标定。
 */
const val ESCAPE_EVIDENCE_WAIT_MS = 4_000L

/**
 * TODO(S6 标定)：停稳后等待新帧/完成度判定的窗口。
 * 沿用静态建图的 2 s 位姿窗口，未按脱困单独标定。
 */
const val ESCAPE_SETTLE_WAIT_MS = 2_000L

/**
 * TODO(S6 标定)：单次会话最多派发的单步数。规格 3.2 参数表未随文本落档，此处是占位，
 * 不得当作已定值；S6 前必须用原文替换。
 */
const val ESCAPE_BUDGET_SEGMENTS = 8

/**
 * TODO(S6 标定)：单次会话最长时长。同上，占位；规格只给了固件单目标上限 600000 ms。
 */
const val ESCAPE_BUDGET_SESSION_MS = 120_000L

/**
 * 四级启用门。禁止跳级：每一级都要有对应的实车证据（S6 台架 / S8 地面）才能进入下一级。
 */
enum class EscapeEnableLevel {
    /** 合入态：只允许单测与影子日志，任何运动派发都必须被拒绝。 */
    GATE_0_MERGED,

    /** 台架架空：轮子离地，验证协议/对账/状态机。 */
    GATE_1_BENCH,

    /** 地面一键脱困：人工触发，受 [ESCAPE_MANUAL_TRIGGER_ENABLED] 控制。 */
    GATE_2_GROUND,

    /** 自主自动升级：受 [ESCAPE_AUTO_UPGRADE_ENABLED] 与全局自主运动总开关双重控制。 */
    GATE_3_AUTO,
}

/** 本次会话由谁发起。影子与台架都不等于“地面自主”。 */
enum class EscapeTrigger { SHADOW, BENCH, MANUAL_GROUND, AUTO_GROUND }

/**
 * 门禁状态。[demonstrated] 记录已经拿到证据、真正跑过的级别；升级只能逐级进行。
 * [globalAutonomyEnabled] 是 App 的全局自主运动总开关（`visionExperimentEnabled`），
 * 进程内状态、重启归零，本类只读不写。
 */
data class EscapeGateState(
    val level: EscapeEnableLevel = EscapeEnableLevel.GATE_0_MERGED,
    val manualTriggerEnabled: Boolean = ESCAPE_MANUAL_TRIGGER_ENABLED,
    val autoUpgradeEnabled: Boolean = ESCAPE_AUTO_UPGRADE_ENABLED,
    val globalAutonomyEnabled: Boolean = false,
    val demonstrated: Set<EscapeEnableLevel> = setOf(EscapeEnableLevel.GATE_0_MERGED),
) {
    /** 返回 null 表示合法，否则是给调用方看的中文原因；不抛异常。 */
    fun invalidReason(): String? {
        if (level !in demonstrated) return "当前级别 ${level.name} 没有实车证据，不能直接启用"
        return null
    }
}

sealed interface EscapeGateVerdict {
    /**
     * [shadowOnly] 为 true 表示只允许单测/影子日志：不得派发任何有限目标。
     */
    data class Allowed(val shadowOnly: Boolean) : EscapeGateVerdict

    data class Refused(val code: String, val detail: String) : EscapeGateVerdict
}

sealed interface EscapeGateChange {
    data class Changed(val gate: EscapeGateState) : EscapeGateChange
    data class Refused(val code: String, val detail: String) : EscapeGateChange
}

/** 门禁唯一入口。所有判定都是纯函数，开关默认 false。 */
object EscapeGates {

    /** 本次触发能不能开始。[EscapeTrigger.SHADOW] 永远允许，但只给影子路径用。 */
    fun entry(gate: EscapeGateState, trigger: EscapeTrigger): EscapeGateVerdict {
        gate.invalidReason()?.let { return EscapeGateVerdict.Refused("GATE_STATE_INVALID", it) }
        return when (trigger) {
            EscapeTrigger.SHADOW -> EscapeGateVerdict.Allowed(shadowOnly = true)

            EscapeTrigger.BENCH -> when {
                gate.level == EscapeEnableLevel.GATE_0_MERGED -> refuse(
                    "GATE_TOO_LOW",
                    "Gate 0 只允许单测/影子日志，台架需要 Gate 1",
                )
                !gate.manualTriggerEnabled -> refuse(
                    "FEATURE_SWITCH_OFF",
                    "ESCAPE_MANUAL_TRIGGER_ENABLED=false",
                )
                else -> EscapeGateVerdict.Allowed(shadowOnly = false)
            }

            EscapeTrigger.MANUAL_GROUND -> when {
                gate.level.ordinal < EscapeEnableLevel.GATE_2_GROUND.ordinal -> refuse(
                    "GATE_TOO_LOW",
                    "地面一键脱困需要 Gate 2，当前 ${gate.level.name}",
                )
                !gate.manualTriggerEnabled -> refuse(
                    "FEATURE_SWITCH_OFF",
                    "ESCAPE_MANUAL_TRIGGER_ENABLED=false",
                )
                else -> EscapeGateVerdict.Allowed(shadowOnly = false)
            }

            // 自动升级必须同时满足：Gate 3 + 自身开关 + 全局自主运动总开关。
            EscapeTrigger.AUTO_GROUND -> when {
                gate.level.ordinal < EscapeEnableLevel.GATE_3_AUTO.ordinal -> refuse(
                    "GATE_TOO_LOW",
                    "自主自动升级需要 Gate 3，当前 ${gate.level.name}",
                )
                !gate.autoUpgradeEnabled -> refuse(
                    "FEATURE_SWITCH_OFF",
                    "ESCAPE_AUTO_UPGRADE_ENABLED=false",
                )
                !gate.globalAutonomyEnabled -> refuse(
                    "AUTONOMY_MASTER_OFF",
                    "全局自主运动总开关未开启",
                )
                else -> EscapeGateVerdict.Allowed(shadowOnly = false)
            }
        }
    }

    /**
     * 逐级升级。[demonstrated] 表示目标级别已经拿到实车证据。跳级、跨级回退、无证据升级
     * 都返回拒绝；本函数不写任何存储，调用方自己保存返回的新状态。
     */
    fun advance(
        gate: EscapeGateState,
        target: EscapeEnableLevel,
        demonstrated: Boolean,
    ): EscapeGateChange {
        val current = gate.level
        if (target.ordinal == current.ordinal) {
            return EscapeGateChange.Refused("GATE_ALREADY_ACTIVE", "已经是 ${current.name}")
        }
        if (target.ordinal != current.ordinal + 1) {
            return EscapeGateChange.Refused(
                "GATE_SKIP_FORBIDDEN",
                "只能逐级升级：${current.name} → ${target.name} 必须先完成中间级别",
            )
        }
        if (!demonstrated) {
            return EscapeGateChange.Refused(
                "GATE_NOT_DEMONSTRATED",
                "${target.name} 尚无实车证据（S6/S8），不能启用",
            )
        }
        when (target) {
            EscapeEnableLevel.GATE_2_GROUND -> if (!gate.manualTriggerEnabled) {
                return EscapeGateChange.Refused(
                    "FEATURE_SWITCH_OFF",
                    "进入 Gate 2 前须开启 ESCAPE_MANUAL_TRIGGER_ENABLED",
                )
            }
            EscapeEnableLevel.GATE_3_AUTO -> {
                if (!gate.autoUpgradeEnabled) {
                    return EscapeGateChange.Refused(
                        "FEATURE_SWITCH_OFF",
                        "进入 Gate 3 前须开启 ESCAPE_AUTO_UPGRADE_ENABLED",
                    )
                }
                if (!gate.globalAutonomyEnabled) {
                    return EscapeGateChange.Refused(
                        "AUTONOMY_MASTER_OFF",
                        "进入 Gate 3 前须开启全局自主运动总开关",
                    )
                }
            }
            else -> Unit
        }
        return EscapeGateChange.Changed(
            gate.copy(level = target, demonstrated = gate.demonstrated + target),
        )
    }

    private fun refuse(code: String, detail: String) =
        EscapeGateVerdict.Refused(code, detail)
}

/** 会话状态，名称与规格逐字对应。 */
enum class EscapeState {
    ENTRY_CHECK,
    EVIDENCE_WAIT,
    SECTOR_PLAN,
    SEG_SUBMIT,
    SEG_POLL,
    SETTLE_VERIFY,
    SUCCEEDED,
    CANCELLED,
    LATCHED,
}

/** 真锁存原因码；只有这五个，新增必须改规格。 */
enum class EscapeLatchReason {
    ESTOP,
    ESCAPE_NO_EXIT,
    ESCAPE_SLIP,
    ESCAPE_EVIDENCE_LOST,
    ESCAPE_BUDGET_EXHAUSTED,
}

/** 停稳后新帧的结论，由 S7/完成度实现给出；本类不猜公式。 */
sealed interface EscapeSettleResult {
    /** 前方退出试算 `D_probe` 已清空：脱困成功。 */
    data object ExitClear : EscapeSettleResult

    /** 仍被挡住，可换扇区继续；[sector] 进入本会话失败黑名单 `B_session`。 */
    data class BlockedAgain(val sector: Int? = null) : EscapeSettleResult

    /** 位移不足/打滑：按规格进入真锁存，等人工。 */
    data object Slip : EscapeSettleResult

    /** 新帧缺失/失效：退回证据等待，不继续派发。 */
    data object EvidenceLost : EscapeSettleResult

    /** 会话预算用尽。 */
    data object BudgetExhausted : EscapeSettleResult
}

/** 状态机事件。所有时间与判定结果由调用方带入。 */
sealed interface EscapeSessionEvent {
    /** 入口/停稳后的证据门结论；null 表示通过。 */
    data class EntryEvidence(val refusal: EscapeEvidenceRefusal?) : EscapeSessionEvent

    /** 等待期间又拿到一帧有效证据。 */
    data object EvidenceReady : EscapeSessionEvent

    /** 规划结果；[planned] 为 false 表示 12 扇区无路可走或无合法原语。 */
    data class PlanProduced(val planned: Boolean, val detail: String = "") : EscapeSessionEvent

    /** S3 已真正提交单步（同一条 goalId）。 */
    data object StepStarted : EscapeSessionEvent

    /** S3 的单步终局。[estopLatched] 来自 ESP 状态帧，用于区分“按了 STOP”和“急停真锁存”。 */
    data class StepEnded(
        val end: EscapeStepEnd,
        val estopLatched: Boolean = false,
    ) : EscapeSessionEvent

    /** 停稳验证结论。 */
    data class Settled(val result: EscapeSettleResult) : EscapeSessionEvent

    /** 全局 STOP / ESTOP / 硬件故障锁存。 */
    data class EStop(val detail: String = "急停/STOP 锁存") : EscapeSessionEvent

    /** 遥控/手动驾驶抢占：取消会话，不锁存。 */
    data object RemoteTakeover : EscapeSessionEvent

    /** 遥控松手：不得恢复脱困。 */
    data object TakeoverReleased : EscapeSessionEvent

    /** 操作员单键解 latch；[operatorConfirmed] 为假时不动作。 */
    data class ClearLatch(val operatorConfirmed: Boolean) : EscapeSessionEvent

    /** 周期节拍：唯一负责证据等待超时、停稳验证超时与会话预算的地方。 */
    data class Tick(val nowMs: Long) : EscapeSessionEvent
}

/** 会话要求调用方执行的下一件事；一次迁移可以有多条（先停再锁存）。 */
sealed interface EscapeSessionAction {
    data class RequestEvidence(val reason: String) : EscapeSessionAction

    /** 交给 S4 规划；[failedSectors] 是本会话失败黑名单 `B_session`。 */
    data class PlanNext(val failedSectors: Set<Int>) : EscapeSessionAction

    /** 把 S4 的单步交给 S3 派发（S3 保证同一 goalId 只发一次，未知先对账）。 */
    data object DispatchStep : EscapeSessionAction

    /** 继续轮询当前 goalId。 */
    data object PollStep : EscapeSessionAction

    /** 停稳后取新帧并验证完成度。 */
    data object VerifySettle : EscapeSessionAction

    /** 立刻 STOP（不是 ESTOP）；链路断时由上层在重连后补发。 */
    data class StopAndHold(val detail: String) : EscapeSessionAction

    /**
     * 只取消脱困自己的有限目标（固件 `CANCELGOAL`），不发全局 STOP：
     * 遥控抢占后操作员正在开车，脱困会话不能把人的动作一起停掉。
     */
    data class CancelGoal(val detail: String) : EscapeSessionAction

    data class Latched(val reason: EscapeLatchReason) : EscapeSessionAction

    data object Succeeded : EscapeSessionAction

    data object Cancelled : EscapeSessionAction

    /** 会话没能启动（门禁/开关拒绝），不产生任何运动。 */
    data class Refused(val detail: String) : EscapeSessionAction
}

data class EscapeSessionSettings(
    val evidenceWaitMs: Long = ESCAPE_EVIDENCE_WAIT_MS,
    val settleWaitMs: Long = ESCAPE_SETTLE_WAIT_MS,
    val maxSegments: Int = ESCAPE_BUDGET_SEGMENTS,
    val maxSessionMs: Long = ESCAPE_BUDGET_SESSION_MS,
) {
    /** 返回 null 表示合法，否则是给调用方看的中文原因；不抛异常。 */
    fun invalidReason(): String? {
        if (evidenceWaitMs <= 0L) return "证据等待宽限必须为正"
        if (settleWaitMs <= 0L) return "停稳验证窗口必须为正"
        if (maxSegments !in 1..64) return "会话段数预算必须在 1..64"
        if (maxSessionMs <= 0L) return "会话时长预算必须为正"
        return null
    }
}

/** 不可变会话状态。除本文件外不要就地改字段。 */
data class EscapeSessionState(
    val state: EscapeState = EscapeState.ENTRY_CHECK,
    val latchReason: EscapeLatchReason? = null,
    val segmentsDispatched: Int = 0,
    val startedAtMs: Long = -1L,
    val enteredStateAtMs: Long = -1L,
    val failedSectors: Set<Int> = emptySet(),
    val lastStepShort: Boolean = false,
    val detail: String = "",
)

data class EscapeSessionTransition(
    val state: EscapeSessionState,
    val actions: List<EscapeSessionAction> = emptyList(),
)

/** S5 唯一入口。 */
object EscapeSession {

    /** 门禁通过才进入 `ESC_ENTRY_CHECK`；否则停在 `ESC_CANCELLED`，不产生运动。 */
    fun start(
        gate: EscapeGateState,
        trigger: EscapeTrigger,
        nowMs: Long,
    ): EscapeSessionTransition = when (val verdict = EscapeGates.entry(gate, trigger)) {
        is EscapeGateVerdict.Refused -> EscapeSessionTransition(
            EscapeSessionState(
                state = EscapeState.CANCELLED,
                startedAtMs = nowMs,
                enteredStateAtMs = nowMs,
                detail = verdict.detail,
            ),
            listOf(EscapeSessionAction.Refused("${verdict.code}：${verdict.detail}")),
        )
        is EscapeGateVerdict.Allowed -> if (verdict.shadowOnly) {
            EscapeSessionTransition(
                EscapeSessionState(
                    state = EscapeState.CANCELLED,
                    startedAtMs = nowMs,
                    enteredStateAtMs = nowMs,
                    detail = "Gate 0 影子模式：只记录证据，不派发运动",
                ),
                listOf(EscapeSessionAction.Refused("SHADOW_ONLY")),
            )
        } else {
            EscapeSessionTransition(
                EscapeSessionState(
                    state = EscapeState.ENTRY_CHECK,
                    startedAtMs = nowMs,
                    enteredStateAtMs = nowMs,
                    detail = "入口证据检查",
                ),
                listOf(EscapeSessionAction.RequestEvidence("ENTRY")),
            )
        }
    }

    fun reduce(
        state: EscapeSessionState,
        event: EscapeSessionEvent,
        nowMs: Long,
        settings: EscapeSessionSettings = EscapeSessionSettings(),
    ): EscapeSessionTransition {
        // 锁存只能被操作员确认的单键解除；任何其他事件（包括 STOP 解除、证据恢复）都不动它。
        if (state.state == EscapeState.LATCHED) {
            return if (event is EscapeSessionEvent.ClearLatch && event.operatorConfirmed) {
                EscapeSessionTransition(
                    state.copy(
                        state = EscapeState.CANCELLED,
                        latchReason = null,
                        enteredStateAtMs = nowMs,
                        detail = "操作员解除锁存；不会自动续跑",
                    ),
                    listOf(EscapeSessionAction.Cancelled),
                )
            } else {
                EscapeSessionTransition(state, emptyList())
            }
        }
        // 终态吸收：成功/取消后不因任何证据或新一轮事件自行重启。
        if (state.state == EscapeState.SUCCEEDED || state.state == EscapeState.CANCELLED) {
            return EscapeSessionTransition(state, emptyList())
        }
        settings.invalidReason()?.let {
            return latch(state, EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, "会话参数非法：$it", nowMs)
        }
        if (nowMs < 0L) {
            return latch(state, EscapeLatchReason.ESCAPE_EVIDENCE_LOST, "时钟无效", nowMs)
        }

        // 全局 STOP 优先于一切（规格：STOP/紧急取消优先于 Brain/网络/任务）。
        if (event is EscapeSessionEvent.EStop) {
            return latch(state, EscapeLatchReason.ESTOP, event.detail, nowMs)
        }
        // 遥控抢占：不锁存，松手也不恢复。
        if (event is EscapeSessionEvent.RemoteTakeover) {
            return cancel(state, "遥控抢占，已取消脱困（松手不恢复）", nowMs)
        }
        if (event is EscapeSessionEvent.TakeoverReleased) {
            return EscapeSessionTransition(state, emptyList())
        }
        if (event is EscapeSessionEvent.Tick) {
            return tick(state, event.nowMs, settings)
        }

        return when (state.state) {
            EscapeState.ENTRY_CHECK -> when (event) {
                is EscapeSessionEvent.EntryEvidence -> if (event.refusal == null) {
                    EscapeSessionTransition(
                        state.copy(
                            state = EscapeState.SECTOR_PLAN,
                            enteredStateAtMs = nowMs,
                            detail = "入口证据通过",
                        ),
                        listOf(EscapeSessionAction.PlanNext(state.failedSectors)),
                    )
                } else {
                    EscapeSessionTransition(
                        state.copy(
                            state = EscapeState.EVIDENCE_WAIT,
                            enteredStateAtMs = nowMs,
                            detail = "入口证据不足：${event.refusal.name}",
                        ),
                        listOf(EscapeSessionAction.RequestEvidence(event.refusal.name)),
                    )
                }
                else -> EscapeSessionTransition(state, emptyList())
            }

            EscapeState.EVIDENCE_WAIT -> when (event) {
                is EscapeSessionEvent.EntryEvidence -> if (event.refusal == null) {
                    EscapeSessionTransition(
                        state.copy(
                            state = EscapeState.SECTOR_PLAN,
                            enteredStateAtMs = nowMs,
                            detail = "证据恢复",
                        ),
                        listOf(EscapeSessionAction.PlanNext(state.failedSectors)),
                    )
                } else {
                    EscapeSessionTransition(
                        state.copy(detail = "仍在等证据：${event.refusal.name}"),
                        listOf(EscapeSessionAction.RequestEvidence(event.refusal.name)),
                    )
                }
                EscapeSessionEvent.EvidenceReady -> EscapeSessionTransition(
                    state.copy(
                        state = EscapeState.SECTOR_PLAN,
                        enteredStateAtMs = nowMs,
                        detail = "证据恢复",
                    ),
                    listOf(EscapeSessionAction.PlanNext(state.failedSectors)),
                )
                else -> EscapeSessionTransition(state, emptyList())
            }

            EscapeState.SECTOR_PLAN -> when (event) {
                is EscapeSessionEvent.PlanProduced -> if (event.planned) {
                    EscapeSessionTransition(
                        state.copy(
                            state = EscapeState.SEG_SUBMIT,
                            enteredStateAtMs = nowMs,
                            detail = event.detail.ifBlank { "已选出单步" },
                        ),
                        listOf(EscapeSessionAction.DispatchStep),
                    )
                } else {
                    latch(
                        state,
                        EscapeLatchReason.ESCAPE_NO_EXIT,
                        event.detail.ifBlank { "12 扇区无可行单步" },
                        nowMs,
                    )
                }
                else -> EscapeSessionTransition(state, emptyList())
            }

            EscapeState.SEG_SUBMIT -> when (event) {
                EscapeSessionEvent.StepStarted -> EscapeSessionTransition(
                    state.copy(
                        state = EscapeState.SEG_POLL,
                        segmentsDispatched = state.segmentsDispatched + 1,
                        enteredStateAtMs = nowMs,
                        detail = "已派发第 ${state.segmentsDispatched + 1} 步",
                    ),
                    listOf(EscapeSessionAction.PollStep),
                )
                // S3 的下发前证据门拒绝：没有运动发生，退回证据等待，不锁存。
                is EscapeSessionEvent.StepEnded ->
                    if (event.end is EscapeStepEnd.NotDispatched) {
                        stepEnded(state, event, nowMs)
                    } else {
                        EscapeSessionTransition(state, emptyList())
                    }
                else -> EscapeSessionTransition(state, emptyList())
            }

            EscapeState.SEG_POLL -> when (event) {
                is EscapeSessionEvent.StepEnded -> stepEnded(state, event, nowMs)
                else -> EscapeSessionTransition(state, emptyList())
            }

            EscapeState.SETTLE_VERIFY -> when (event) {
                is EscapeSessionEvent.Settled -> settled(state, event.result, nowMs)
                else -> EscapeSessionTransition(state, emptyList())
            }

            // 终态与 LATCHED 已在上面处理。
            EscapeState.SUCCEEDED, EscapeState.CANCELLED, EscapeState.LATCHED ->
                EscapeSessionTransition(state, emptyList())
        }
    }

    // ---- 单步终局映射 ------------------------------------------------------------------------

    private fun stepEnded(
        state: EscapeSessionState,
        event: EscapeSessionEvent.StepEnded,
        nowMs: Long,
    ): EscapeSessionTransition = when (val end = event.end) {
        is EscapeStepEnd.Done -> EscapeSessionTransition(
            state.copy(
                state = EscapeState.SETTLE_VERIFY,
                lastStepShort = false,
                enteredStateAtMs = nowMs,
                detail = "单步到位：${end.reason.wire}",
            ),
            listOf(EscapeSessionAction.VerifySettle),
        )

        is EscapeStepEnd.Short -> EscapeSessionTransition(
            state.copy(
                state = EscapeState.SETTLE_VERIFY,
                lastStepShort = true,
                enteredStateAtMs = nowMs,
                detail = "单步差容差：${end.reason.wire}，改看新帧",
            ),
            listOf(EscapeSessionAction.VerifySettle),
        )

        is EscapeStepEnd.Cancelled -> cancel(
            state,
            "单步被抢占：${end.reason.wire}（不锁存，松手不恢复）",
            nowMs,
        )

        is EscapeStepEnd.Refused -> when (end.code) {
            EscapeRejectCode.ESTOP_LATCHED ->
                latch(state, EscapeLatchReason.ESTOP, "固件回执 ${end.raw}", nowMs)
            else -> latch(
                state,
                EscapeLatchReason.ESCAPE_NO_EXIT,
                "固件拒绝受理：${end.raw}",
                nowMs,
            )
        }

        is EscapeStepEnd.Aborted -> when (end.reason) {
            EscapeGoalReason.STOPPED -> if (event.estopLatched) {
                latch(state, EscapeLatchReason.ESTOP, "STOPPED + ESTOP 锁存", nowMs)
            } else {
                cancel(state, "STOPPED（非急停锁存）", nowMs)
            }
            EscapeGoalReason.IMU_LOST ->
                latch(state, EscapeLatchReason.ESCAPE_EVIDENCE_LOST, "IMU 丢失", nowMs)
            // 截止到点仍没走完：按打滑/卡阻处理，进入真锁存等人工，不自动续跑。
            EscapeGoalReason.GOAL_EXPIRED ->
                latch(state, EscapeLatchReason.ESCAPE_SLIP, "单步截止未完成", nowMs)
            else -> latch(
                state,
                EscapeLatchReason.ESCAPE_SLIP,
                "单步中止：${end.reason.wire}",
                nowMs,
            )
        }

        // 无法确认是否动过：既不当作成功，也不自动再来一步。
        is EscapeStepEnd.Unconfirmed -> latch(
            state,
            EscapeLatchReason.ESCAPE_SLIP,
            "单步结果未确认：${end.detail}",
            nowMs,
        )

        // 根本没派发（证据门/围栏拒绝）：没有任何运动，退回证据等待，不锁存。
        is EscapeStepEnd.NotDispatched -> EscapeSessionTransition(
            state.copy(
                state = EscapeState.EVIDENCE_WAIT,
                enteredStateAtMs = nowMs,
                detail = "未派发：${end.detail}",
            ),
            listOf(EscapeSessionAction.RequestEvidence(end.detail)),
        )
    }

    private fun settled(
        state: EscapeSessionState,
        result: EscapeSettleResult,
        nowMs: Long,
    ): EscapeSessionTransition = when (result) {
        EscapeSettleResult.ExitClear -> EscapeSessionTransition(
            state.copy(
                state = EscapeState.SUCCEEDED,
                enteredStateAtMs = nowMs,
                detail = "退出试算清空，脱困成功",
            ),
            listOf(EscapeSessionAction.Succeeded),
        )

        is EscapeSettleResult.BlockedAgain -> {
            val failed = if (result.sector == null) state.failedSectors
            else state.failedSectors + result.sector
            EscapeSessionTransition(
                state.copy(
                    state = EscapeState.SECTOR_PLAN,
                    failedSectors = failed,
                    enteredStateAtMs = nowMs,
                    detail = "停稳后仍受阻，换扇区重新规划",
                ),
                listOf(EscapeSessionAction.PlanNext(failed)),
            )
        }

        EscapeSettleResult.Slip -> latch(
            state,
            EscapeLatchReason.ESCAPE_SLIP,
            "停稳验证打滑/位移不足",
            nowMs,
        )

        EscapeSettleResult.EvidenceLost -> EscapeSessionTransition(
            state.copy(
                state = EscapeState.EVIDENCE_WAIT,
                enteredStateAtMs = nowMs,
                detail = "停稳后无新帧，退回证据等待",
            ),
            listOf(EscapeSessionAction.RequestEvidence("SETTLE")),
        )

        EscapeSettleResult.BudgetExhausted -> latch(
            state,
            EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED,
            "会话预算用尽",
            nowMs,
        )
    }

    // ---- 超时、预算与终态 --------------------------------------------------------------------

    private fun tick(
        state: EscapeSessionState,
        nowMs: Long,
        settings: EscapeSessionSettings,
    ): EscapeSessionTransition {
        if (state.startedAtMs >= 0L && nowMs - state.startedAtMs >= settings.maxSessionMs) {
            return latch(state, EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, "会话时长预算用尽", nowMs)
        }
        if (state.segmentsDispatched >= settings.maxSegments) {
            return latch(state, EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, "会话段数预算用尽", nowMs)
        }
        val inStateFor = if (state.enteredStateAtMs < 0L) 0L else nowMs - state.enteredStateAtMs
        return when (state.state) {
            EscapeState.EVIDENCE_WAIT -> if (inStateFor >= settings.evidenceWaitMs) {
                latch(state, EscapeLatchReason.ESCAPE_EVIDENCE_LOST, "证据等待超时", nowMs)
            } else {
                EscapeSessionTransition(state, emptyList())
            }
            EscapeState.SETTLE_VERIFY -> if (inStateFor >= settings.settleWaitMs) {
                latch(state, EscapeLatchReason.ESCAPE_SLIP, "停稳验证超时", nowMs)
            } else {
                EscapeSessionTransition(state, emptyList())
            }
            else -> EscapeSessionTransition(state, emptyList())
        }
    }

    private fun latch(
        state: EscapeSessionState,
        reason: EscapeLatchReason,
        detail: String,
        nowMs: Long,
    ): EscapeSessionTransition = EscapeSessionTransition(
        state.copy(
            state = EscapeState.LATCHED,
            latchReason = reason,
            enteredStateAtMs = nowMs,
            detail = detail,
        ),
        listOf(
            EscapeSessionAction.StopAndHold(detail),
            EscapeSessionAction.Latched(reason),
        ),
    )

    private fun cancel(
        state: EscapeSessionState,
        detail: String,
        nowMs: Long,
    ): EscapeSessionTransition = EscapeSessionTransition(
        state.copy(
            state = EscapeState.CANCELLED,
            latchReason = null,
            enteredStateAtMs = nowMs,
            detail = detail,
        ),
        listOf(
            EscapeSessionAction.CancelGoal(detail),
            EscapeSessionAction.Cancelled,
        ),
    )
}
