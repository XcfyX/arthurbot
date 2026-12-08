package dev.mibot.core.autonomy

import dev.mibot.core.events.EventJournal

/**
 * 闸门拒绝原因。**稳定错误码**，UI、日志和 AI 回执都按这些码判断，不靠文案。
 * 见 `docs/contracts/system-contract.md` §14。
 */
enum class GateErrorCode {
    UNKNOWN_TOOL,
    FORBIDDEN_AUTONOMOUS,
    CLOCK_INVALID,
    MANUAL_OVERRIDE,
    DEADLINE_EXPIRED,
    ARM_STATE_UNKNOWN,
    NOT_ARMED,
    STOP_LATCHED,
    ENVIRONMENT_MISSING,
    ENVIRONMENT_STALE,
    PARAM_MISSING,
    PARAM_UNKNOWN,
    PARAM_TYPE,
    PARAM_OUT_OF_RANGE,
    PARAM_STRING_TOO_LONG,
    PARAM_VALUE_NOT_ALLOWED,
    GOAL_OUT_OF_BOUNDS,
    /** 目标在物理上不可达（例如本机云台没有 pitch 轴）：拒绝，不钳位、不换成别的目标。 */
    INVALID_TARGET,
}

/** 允许目标点所在的矩形范围（世界坐标，米）。 */
data class GateBounds(val minXM: Double, val minYM: Double, val maxXM: Double, val maxYM: Double) {
    init {
        require(minXM.isFinite() && minYM.isFinite() && maxXM.isFinite() && maxYM.isFinite()) {
            "GateBounds 必须是有限值"
        }
        require(minXM <= maxXM && minYM <= maxYM) { "GateBounds 的 min 不能大于 max" }
    }

    fun contains(xM: Double, yM: Double): Boolean =
        xM.isFinite() && yM.isFinite() && xM in minXM..maxXM && yM in minYM..maxYM
}

data class SafetyGateConfig(
    /** 单条运动意图的最大速度（米/秒），只钳制、不放大。 */
    val maxSpeedMps: Double = 0.25,
    /** 单条相对位移的最大绝对值（米），只钳制。越界目标坐标不做钳制，直接拒绝。 */
    val maxDistanceM: Double = 2.0,
    /** 单条意图的超时上限（毫秒）。 */
    val maxTimeoutMs: Long = 20_000L,
    /** 运动类工具要求环境快照的新鲜度上限（毫秒）。 */
    val maxSnapshotAgeMs: Long = 2_000L,
    /** 原地/相对转向的最大角度（度）。 */
    val maxTurnDeg: Double = 180.0,
    /** 目标点矩形；null 表示只按工具 schema 的范围校验。 */
    val goalBounds: GateBounds? = null,
) {
    init {
        require(maxSpeedMps.isFinite() && maxSpeedMps in 0.02..1.0) { "maxSpeedMps 必须在 [0.02, 1.0]" }
        require(maxDistanceM.isFinite() && maxDistanceM in 0.01..10.0) { "maxDistanceM 必须在 [0.01, 10.0]" }
        require(maxTimeoutMs in 1L..600_000L) { "maxTimeoutMs 必须在 [1, 600000]" }
        require(maxSnapshotAgeMs > 0L) { "maxSnapshotAgeMs 必须为正" }
        require(maxTurnDeg.isFinite() && maxTurnDeg in 1.0..360.0) { "maxTurnDeg 必须在 [1, 360]" }
    }
}

/**
 * 闸门输入：控制权状态 + 当前环境快照。所有「不知道」都用 null，闸门会拒绝而不是猜。
 */
data class GateContext(
    val nowMs: Long,
    /** null = 授权状态未知，运动类工具一律拒绝。 */
    val armed: Boolean?,
    val manualOverride: Boolean = false,
    val stopLatched: Boolean = false,
    /** 任务的截止时刻；null = 无截止要求。 */
    val deadlineMs: Long? = null,
    val snapshot: VehicleEnvironmentSnapshot? = null,
)

/**
 * 闸门放行后产出的执行意图。
 *
 * **这不是运动许可**：下游仍必须经过 STOP / watchdog / 250 ms 租约 / ARM / 限幅 / 控制身份；
 * 本对象没有任何写 PWM / H 桥 / 串口的接口，[SafetyGate] 也不持有执行器。
 */
data class ExecutionIntent(
    val tool: String,
    /** 校验并钳制后的参数（NUMBER 统一为 Double）。 */
    val args: Map<String, Any>,
    val timeoutMs: Long,
    val deadlineMs: Long?,
    /** 被钳制过的字段名；空列表表示原值合法。 */
    val clampedFields: List<String>,
    val idempotent: Boolean,
)

sealed interface GateDecision {
    data class Allow(val intent: ExecutionIntent) : GateDecision

    data class Reject(
        val code: GateErrorCode,
        val detail: String,
        val field: String? = null,
    ) : GateDecision
}

/**
 * 停止类工具：安全方向，闸门不得以截止时间/锁存/授权状态/快照新鲜度拦截。
 *
 * `stop_motion` 是紧急停止，`stop_mapping` / `stop_exploration` 是任务级取消
 * （任务书里的 EMERGENCY_STOP / GOAL_CANCEL / GESTURE_STOP 在本仓库没有同名工具：
 * 紧急停止与手势停止都走 `stop_motion`，取消当前目标走 `stop_exploration`）。
 */
internal val STOP_LIKE_TOOLS: Set<String> = setOf(
    ActionToolRegistry.STOP,
    ActionToolRegistry.STOP_MAPPING,
    ActionToolRegistry.STOP_EXPLORATION,
)

/**
 * 任务书 `cmd.isStopLike()` 在 `SafetyGate` 层的对应实现。
 *
 * `ToolCall` 上没有 `isStopLike` 方法，停止语义由工具名承载（[STOP_LIKE_TOOLS]）；
 * 这里先经注册表解析别名，再按正式名判断。
 */
internal fun ToolCall.isStopLike(registry: ActionToolRegistry = ActionToolRegistry.default): Boolean {
    val resolved = registry.tool(tool)?.name ?: return false
    return resolved in STOP_LIKE_TOOLS
}

/**
 * AI 决策到执行的**唯一闸门**。
 *
 * **不变量：停止豁免优先于截止时间。** 停止类工具（[STOP_LIKE_TOOLS]）先于截止时间、
 * STOP 锁存、授权状态和快照新鲜度判定，直接放行到传输层：任务过期后到达的 STOP /
 * 任务取消必须能停下已经跑过期的动作，闸门不得把它变成 `DEADLINE_EXPIRED`。
 * 截止时间、锁存和过期帧只能限制**运动**，永远不能拒掉停止。
 *
 * 判定顺序（固定，错误码稳定）：
 * 1. 未注册工具 → `UNKNOWN_TOOL`；禁止自主调用的工具 → `FORBIDDEN_AUTONOMOUS`（即使 armed）；
 * 2. 时钟非法 → `CLOCK_INVALID`；人工接管 → `MANUAL_OVERRIDE`（人工优先于一切 AI 动作）；
 * 3. **停止类工具立即放行**（`Allow`）：不查截止时间、不查锁存、不查 armed 与快照，并写审计
 *    （审计是旁路，日志故障不得改变放行结果）；
 * 4. STOP 锁存（`GateContext.stopLatched`）→ `STOP_LATCHED`，拒绝全部**运动类**工具（只读工具
 *    get_status/observe_scene/speak/表情仍放行，与 [ActionToolRegistry] 的权限分级一致）；
 * 5. 截止时间已过 → `DEADLINE_EXPIRED`（停止类工具已在上一步放行，不受此限）；
 * 6. 运动类工具 `armed != true` → `NOT_ARMED` / `ARM_STATE_UNKNOWN`（只读工具不看 armed）；
 * 7. 运动类工具必须有新鲜快照，否则 `ENVIRONMENT_MISSING` / `ENVIRONMENT_STALE`；
 * 8. 参数严格校验（缺参/多参/错类型/越界），错误码映射到 `PARAM_*`；
 * 9. 物理不可达的目标（带 pitch 的 `gimbal_look_at`）→ `INVALID_TARGET`，不钳位、不换成别的目标；
 * 10. 合法但超包络的值（距离/速度/角度/超时）**钳制**并在意图里标 `clampedFields`；
 *     目标坐标越界**拒绝**（`GOAL_OUT_OF_BOUNDS`），绝不吸附到最近可通行格。
 *
 * 闸门只产出 [ExecutionIntent] 或 [GateDecision.Reject]，从不调用执行器、从不写 PWM。
 */
class SafetyGate(
    private val registry: ActionToolRegistry = ActionToolRegistry.default,
    private val config: SafetyGateConfig = SafetyGateConfig(),
    /** 审计出口：停止类豁免等放行决定写 [EventJournal]；null 表示宿主未接日志。 */
    private val auditJournal: EventJournal? = null,
) {
    fun evaluate(call: ToolCall, context: GateContext): GateDecision {
        val tool = registry.tool(call.tool) ?: return GateDecision.Reject(
            GateErrorCode.UNKNOWN_TOOL, "未注册的工具：${call.tool}",
        )
        if (tool.permission == ToolPermission.FORBIDDEN_AUTONOMOUS) return GateDecision.Reject(
            GateErrorCode.FORBIDDEN_AUTONOMOUS,
            "工具 ${tool.name} 禁止自主调用（${tool.description}）",
        )
        if (context.nowMs < 0L) return GateDecision.Reject(
            GateErrorCode.CLOCK_INVALID, "时钟非法：${context.nowMs}",
        )
        if (context.manualOverride) return GateDecision.Reject(
            GateErrorCode.MANUAL_OVERRIDE, "人工接管中，AI 动作一律不执行",
        )

        // ① 停止类命令优先：截止时间、锁存、授权、快照都不能拦停。
        //    过期任务里迟到的 STOP / 取消也必须到传输层，否则已经跑过截止时间的目标收不到停止。
        if (call.isStopLike(registry)) {
            val stopIntent = ExecutionIntent(
                tool = tool.name,
                // stop_* 工具没有参数；即使调用方塞了多余参数，也不因此拦掉安全方向。
                args = emptyMap(),
                timeoutMs = minOf(tool.timeoutMs, config.maxTimeoutMs),
                // 停止意图不携带截止时间：它在任何时刻都必须能执行。
                deadlineMs = null,
                clampedFields = emptyList(),
                idempotent = tool.idempotent,
            )
            // 审计是旁路，停止是主路：EventJournal 或其宿主回调抛任何异常都不能拦住 Allow。
            runCatching { auditStopExemption(tool, context) }
            return GateDecision.Allow(stopIntent)
        }

        // 权限契约（[ActionToolRegistry]）：只有 [ToolPermission.REQUIRES_ARMED] 的工具驱动电机。
        // READ_ONLY（get_status / observe_scene / speak / 表情）不产生运动，STOP 锁存和未 ARM
        // 都不是拒绝它们的理由——锁存期间仍然要能查状态、说明情况。
        val needsArm = tool.permission == ToolPermission.REQUIRES_ARMED || tool.producesMotion

        // ② 全局急停锁存：只挡需要运动的命令。
        if (needsArm && context.stopLatched) return GateDecision.Reject(
            GateErrorCode.STOP_LATCHED, "STOP 已锁存，需显式恢复后才能运动",
        )

        // ③ 常规闸门：截止时间 → 授权 → 快照新鲜度。
        val deadline = context.deadlineMs
        if (deadline != null && deadline <= context.nowMs) return GateDecision.Reject(
            GateErrorCode.DEADLINE_EXPIRED, "任务截止时间已过（deadline=$deadline, now=${context.nowMs}）",
        )
        if (needsArm) when (context.armed) {
            null -> return GateDecision.Reject(
                GateErrorCode.ARM_STATE_UNKNOWN, "运动授权状态未知，拒绝 ${tool.name}",
            )
            false -> return GateDecision.Reject(
                GateErrorCode.NOT_ARMED, "未授权运动（armed=false），拒绝 ${tool.name}",
            )
            true -> Unit
        }
        if (tool.producesMotion) {
            val snapshot = context.snapshot
                ?: return GateDecision.Reject(
                    GateErrorCode.ENVIRONMENT_MISSING, "运动类工具缺少环境快照，拒绝 ${tool.name}",
                )
            val age = context.nowMs - snapshot.capturedAtMs
            if (age < 0L || age > config.maxSnapshotAgeMs) return GateDecision.Reject(
                GateErrorCode.ENVIRONMENT_STALE,
                "环境快照过期（age=$age ms，上限 ${config.maxSnapshotAgeMs} ms），拒绝 ${tool.name}",
            )
            if (snapshot.chassis.connected == false) return GateDecision.Reject(
                GateErrorCode.NOT_ARMED,
                "底盘未连接（connected=false），拒绝运动工具 ${tool.name}",
            )
        }

        val normalized = when (val validation = registry.validate(call)) {
            is ToolValidation.Ok -> validation.normalized.toMutableMap()
            is ToolValidation.Invalid -> return GateDecision.Reject(
                gateCode(validation.code), validation.detail, validation.field,
            )
        }

        val clamped = mutableListOf<String>()

        // 物理能力检查：飞利浦 DLK35102 只有偏航轴，没有 pitch 轴。
        // 带 pitch 目标的调用显式拒绝（INVALID_TARGET），不钳位、不把 0 当成"可以"。
        if (tool.name == ActionToolRegistry.GIMBAL_LOOK && "pitch_deg" in normalized) {
            return GateDecision.Reject(
                GateErrorCode.INVALID_TARGET,
                "本机云台没有物理 pitch 轴：不接受 pitch 目标（pitch_deg=${normalized["pitch_deg"]}）",
                "pitch_deg",
            )
        }

        val maxTurn = config.maxTurnDeg
        normalized["angle_deg"]?.let { value ->
            val number = value as Double
            if (number < -maxTurn || number > maxTurn) {
                normalized["angle_deg"] = number.coerceIn(-maxTurn, maxTurn)
                clamped += "angle_deg"
            }
        }
        normalized["distance_m"]?.let { value ->
            val number = value as Double
            if (number < -config.maxDistanceM || number > config.maxDistanceM) {
                normalized["distance_m"] = number.coerceIn(-config.maxDistanceM, config.maxDistanceM)
                clamped += "distance_m"
            }
        }
        normalized["speed_mps"]?.let { value ->
            val number = value as Double
            val upper = minOf(config.maxSpeedMps, 0.25)
            if (number > upper) {
                normalized["speed_mps"] = upper
                clamped += "speed_mps"
            }
        }

        if (tool.name == "navigate_to_point") {
            val bounds = config.goalBounds
            val x = normalized["x"] as Double
            val y = normalized["y"] as Double
            if (bounds != null && !bounds.contains(x, y)) {
                return GateDecision.Reject(
                    GateErrorCode.GOAL_OUT_OF_BOUNDS,
                    "目标 ($x, $y) 在允许范围外，不吸附、不截断，直接拒绝",
                )
            }
        }

        val timeout = minOf(tool.timeoutMs, config.maxTimeoutMs)
        return GateDecision.Allow(
            ExecutionIntent(
                tool = tool.name,
                args = normalized,
                timeoutMs = timeout,
                deadlineMs = deadline,
                clampedFields = clamped.toList(),
                idempotent = tool.idempotent,
            ),
        )
    }

    /**
     * 停止类豁免的审计记录。写 `safety_gate` 模块、`STOP_EXEMPT` 事件，带当时的放行时刻
     * `now=`、截止时间、授权与锁存状态；事后据此判断停止是否发生在截止时间之后。
     * `manualOverride` 为 true 时闸门在进入豁免前就已拒绝，豁免记录里它恒为 false，故不写。
     * 审计是旁路，本方法抛异常不影响 [evaluate] 已决定的放行。
     */
    private fun auditStopExemption(tool: ActionTool, context: GateContext) {
        auditJournal?.record(
            module = "safety_gate",
            event = "STOP_EXEMPT",
            state = "allow",
            result = "tool=${tool.name} deadline=${context.deadlineMs} now=${context.nowMs} " +
                "armed=${context.armed} stopLatched=${context.stopLatched}",
        )
    }

    private fun gateCode(code: ToolErrorCode): GateErrorCode = when (code) {
        ToolErrorCode.UNKNOWN_TOOL -> GateErrorCode.UNKNOWN_TOOL
        ToolErrorCode.MISSING_PARAM -> GateErrorCode.PARAM_MISSING
        ToolErrorCode.UNKNOWN_PARAM -> GateErrorCode.PARAM_UNKNOWN
        ToolErrorCode.PARAM_TYPE -> GateErrorCode.PARAM_TYPE
        ToolErrorCode.PARAM_OUT_OF_RANGE -> GateErrorCode.PARAM_OUT_OF_RANGE
        ToolErrorCode.PARAM_STRING_TOO_LONG -> GateErrorCode.PARAM_STRING_TOO_LONG
        ToolErrorCode.PARAM_VALUE_NOT_ALLOWED -> GateErrorCode.PARAM_VALUE_NOT_ALLOWED
    }
}
