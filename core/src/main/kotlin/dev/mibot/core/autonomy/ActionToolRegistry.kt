package dev.mibot.core.autonomy

/**
 * AI 可调用工具的参数类型。校验在注册表处做，绝不静默改类型或截断。
 */
enum class ToolParamKind { NUMBER, BOOLEAN, STRING }

/**
 * 工具的权限分级，与任务书 / 契约 §6.2 / §8 对齐：
 *
 * - [READ_ONLY]：只读或不驱动底盘的展示动作（状态查询、说话、表情）。不产生运动，
 *   但仍经过闸门，闸门可以因人工接管等策略拒绝。
 * - [REQUIRES_ARMED]：会驱动底盘或云台电机的动作。`armed != true` 时闸门一律拒绝
 *   （`stop_motion` 为安全方向例外，见 [SafetyGate]）。
 * - [FORBIDDEN_AUTONOMOUS]：任何自主决策都不得调用的工具（运动授权、改安全限值、
 *   刷固件、擦地图、保存标定等）。即使 `armed=true` 也拒绝，错误码
 *   [GateErrorCode.FORBIDDEN_AUTONOMOUS]。
 */
enum class ToolPermission { READ_ONLY, REQUIRES_ARMED, FORBIDDEN_AUTONOMOUS }

/** 单个参数的 schema。NUMBER 用闭区间 [min, max]；STRING 用 [maxLength] 与可选 [allowedValues]。 */
data class ToolParamSpec(
    val name: String,
    val kind: ToolParamKind,
    val required: Boolean = true,
    val min: Double? = null,
    val max: Double? = null,
    val maxLength: Int? = null,
    val allowedValues: Set<String>? = null,
    val note: String = "",
) {
    init {
        require(name.isNotBlank()) { "参数名不能为空" }
        require(kind == ToolParamKind.NUMBER || (min == null && max == null)) {
            "只有 NUMBER 参数可以有 min/max：$name"
        }
        require(kind == ToolParamKind.STRING || maxLength == null) {
            "只有 STRING 参数可以有 maxLength：$name"
        }
        require(kind == ToolParamKind.STRING || allowedValues == null) {
            "只有 STRING 参数可以有 allowedValues：$name"
        }
        if (kind == ToolParamKind.NUMBER) {
            require((min == null) == (max == null)) { "NUMBER 参数必须同时给出 min/max 或都不给：$name" }
            if (min != null && max != null) {
                require(min.isFinite() && max.isFinite() && min <= max) { "NUMBER 参数范围非法：$name" }
            }
        }
        require(maxLength == null || maxLength > 0) { "maxLength 必须为正：$name" }
    }
}

/**
 * 一个可调用工具的定义。
 *
 * - [timeoutMs] 是执行上限，闸门会再按 `SafetyGateConfig.maxTimeoutMs` 钳制；
 * - [idempotent] + [idempotencyNote] 明确「重复调用是否安全」，执行器据此决定去重；
 * - [producesMotion] 为 true 时闸门要求新鲜的环境快照，并把参数限制在运动包络内。
 */
data class ActionTool(
    val name: String,
    val description: String,
    val permission: ToolPermission,
    val timeoutMs: Long,
    val idempotent: Boolean,
    val idempotencyNote: String,
    val params: List<ToolParamSpec> = emptyList(),
    val producesMotion: Boolean = false,
) {
    init {
        require(name.isNotBlank()) { "工具名不能为空" }
        require(timeoutMs > 0L) { "timeoutMs 必须为正：$name" }
        require(idempotencyNote.isNotBlank()) { "必须说明幂等性：$name" }
        require(params.map { it.name }.toSet().size == params.size) { "参数名重复：$name" }
    }

    val paramNames: List<String> get() = params.map { it.name }
}

/** 一次工具调用请求。参数保持调用方给的原始类型，由注册表统一校验。 */
data class ToolCall(val tool: String, val args: Map<String, Any?> = emptyMap())

enum class ToolErrorCode {
    UNKNOWN_TOOL,
    MISSING_PARAM,
    UNKNOWN_PARAM,
    PARAM_TYPE,
    PARAM_OUT_OF_RANGE,
    PARAM_STRING_TOO_LONG,
    PARAM_VALUE_NOT_ALLOWED,
}

sealed interface ToolValidation {
    /** 校验通过；[normalized] 是校验后的强类型值（NUMBER → Double，BOOLEAN → Boolean，STRING → String）。 */
    data class Ok(val tool: ActionTool, val normalized: Map<String, Any>) : ToolValidation

    data class Invalid(val code: ToolErrorCode, val detail: String, val field: String? = null) : ToolValidation
}

/**
 * 工具注册表：定义、schema 校验与权限分级。
 *
 * 默认工具集覆盖任务书要求的 走 / 转 / 停 / 建图开关 / 探索开始停止 / 回程 / 云台 /
 * 表情 / 说话，以及**只能拒绝、不能自主调用**的危险工具。这里只做定义与校验；
 * 真正的执行意图与拒绝由 [SafetyGate] 产出。
 *
 * 建图开关 `start_mapping` / `stop_mapping` 属于 REQUIRES_ARMED：它们会驱动底盘扫描。
 */
class ActionToolRegistry(
    val tools: List<ActionTool> = defaultTools(),
    /** 旧名 → 正式名。只做名称解析，不新增工具，不影响 schema 与权限。见 [DEFAULT_ALIASES]。 */
    private val aliases: Map<String, String> = DEFAULT_ALIASES,
) {
    private val byName: Map<String, ActionTool> = tools.associateBy { it.name }

    init {
        require(byName.size == tools.size) { "工具名重复" }
    }

    fun tool(name: String): ActionTool? = byName[name] ?: aliases[name]?.let { byName[it] }

    fun names(): List<String> = tools.map { it.name }

    fun forPermission(permission: ToolPermission): List<ActionTool> =
        tools.filter { it.permission == permission }

    /** 严格校验：缺参、多参、错类型、越界一律拒绝；不做隐式转换或截断。 */
    fun validate(call: ToolCall): ToolValidation {
        val tool = tool(call.tool) ?: return ToolValidation.Invalid(
            ToolErrorCode.UNKNOWN_TOOL, "未注册的工具：${call.tool}",
        )
        val normalized = mutableMapOf<String, Any>()
        for (spec in tool.params) {
            if (!call.args.containsKey(spec.name)) {
                if (spec.required) return ToolValidation.Invalid(
                    ToolErrorCode.MISSING_PARAM, "缺少参数 ${spec.name}", spec.name,
                )
                continue
            }
            val value = call.args[spec.name] ?: return ToolValidation.Invalid(
                ToolErrorCode.PARAM_TYPE, "参数 ${spec.name} 显式为 null", spec.name,
            )
            when (spec.kind) {
                ToolParamKind.NUMBER -> {
                    if (value !is Number) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_TYPE, "参数 ${spec.name} 必须是数字，收到 ${value::class.simpleName}", spec.name,
                    )
                    val number = value.toDouble()
                    if (!number.isFinite()) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_OUT_OF_RANGE, "参数 ${spec.name} 必须是有限值", spec.name,
                    )
                    if ((spec.min != null && number < spec.min) || (spec.max != null && number > spec.max)) {
                        return ToolValidation.Invalid(
                            ToolErrorCode.PARAM_OUT_OF_RANGE,
                            "参数 ${spec.name}=$number 超出 [${spec.min}, ${spec.max}]", spec.name,
                        )
                    }
                    normalized[spec.name] = number
                }
                ToolParamKind.BOOLEAN -> {
                    if (value !is Boolean) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_TYPE, "参数 ${spec.name} 必须是布尔值", spec.name,
                    )
                    normalized[spec.name] = value
                }
                ToolParamKind.STRING -> {
                    if (value !is String) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_TYPE, "参数 ${spec.name} 必须是字符串", spec.name,
                    )
                    if (value.isBlank()) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_OUT_OF_RANGE, "参数 ${spec.name} 不能为空", spec.name,
                    )
                    if (spec.maxLength != null && value.length > spec.maxLength) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_STRING_TOO_LONG,
                        "参数 ${spec.name} 长度 ${value.length} 超过 ${spec.maxLength}", spec.name,
                    )
                    if (spec.allowedValues != null && value !in spec.allowedValues) return ToolValidation.Invalid(
                        ToolErrorCode.PARAM_VALUE_NOT_ALLOWED,
                        "参数 ${spec.name}=$value 不在允许集合 ${spec.allowedValues}", spec.name,
                    )
                    normalized[spec.name] = value
                }
            }
        }
        val unknown = call.args.keys - tool.paramNames.toSet()
        if (unknown.isNotEmpty()) return ToolValidation.Invalid(
            ToolErrorCode.UNKNOWN_PARAM, "工具 ${tool.name} 不认识参数：$unknown", unknown.first(),
        )
        return ToolValidation.Ok(tool, normalized)
    }

    companion object {
        const val MOVE = "move_relative"
        const val TURN = "turn_in_place"
        const val STOP = "stop_motion"
        const val START_MAPPING = "start_mapping"
        const val STOP_MAPPING = "stop_mapping"
        const val START_EXPLORATION = "start_exploration"
        const val STOP_EXPLORATION = "stop_exploration"
        const val RETURN_HOME = "return_home"
        const val GIMBAL_LOOK = "gimbal_look_at"
        const val GIMBAL_SCAN = "gimbal_scan_surroundings"
        const val GIMBAL_TRACK_TARGET = "gimbal_track_target"
        const val GIMBAL_RECENTER = "gimbal_recenter"
        const val EXPRESSION = "set_expression"
        const val SPEAK = "speak"

        /** 契约 §5.3 的四个 AI 云台工具（正式名）。 */
        val GIMBAL_TOOLS: Set<String> = setOf(GIMBAL_LOOK, GIMBAL_SCAN, GIMBAL_TRACK_TARGET, GIMBAL_RECENTER)

        /**
         * 旧名 → 正式名。§6.2 的工具表用的是 `gimbal_scan`，注册表按 §5.3 的
         * `gimbal_scan_surroundings` 定义工具，这里只让旧名解析到同一份定义，
         * **不额外增加一个可调用工具**，也不改参数与权限。
         */
        val DEFAULT_ALIASES: Map<String, String> = mapOf("gimbal_scan" to GIMBAL_SCAN)

        val default: ActionToolRegistry by lazy { ActionToolRegistry(defaultTools()) }

        /** 工具集本身是纯数据；每次调用返回新实例，调用方可以裁剪出子集。 */
        fun defaultTools(): List<ActionTool> = listOf(
            ActionTool(
                name = "get_status",
                description = "读取机器人当前状态摘要（底盘、雷达、地图、电量、链路）。",
                permission = ToolPermission.READ_ONLY,
                timeoutMs = 1_000L,
                idempotent = true,
                idempotencyNote = "纯读取，无副作用。",
            ),
            ActionTool(
                name = "observe_scene",
                description = "让视觉链路拍一帧并给出场景描述。",
                permission = ToolPermission.READ_ONLY,
                timeoutMs = 8_000L,
                idempotent = false,
                idempotencyNote = "每次调用可能返回更新的画面，不能当作同一次观测。",
                params = listOf(
                    ToolParamSpec("prompt", ToolParamKind.STRING, required = false, maxLength = 200, note = "给视觉模型的提示词"),
                ),
            ),
            ActionTool(
                name = SPEAK,
                description = "说一句话（进入 TTS 队列即返回）。",
                permission = ToolPermission.READ_ONLY,
                timeoutMs = 1_000L,
                idempotent = false,
                idempotencyNote = "文本只播放一次；重试会重复播放。",
                params = listOf(
                    // 与 CanonicalDecision（≤500）/ RobotAction.Speak（1–500）/ Skills.kt ExecutionValidator 同界。
                    ToolParamSpec("text", ToolParamKind.STRING, maxLength = 500, note = "≤500 字"),
                ),
            ),
            ActionTool(
                name = EXPRESSION,
                description = "切换表情（屏幕显示，不驱动底盘）。",
                permission = ToolPermission.READ_ONLY,
                timeoutMs = 1_000L,
                idempotent = true,
                idempotencyNote = "同一表情重复设置结果相同。",
                params = listOf(
                    ToolParamSpec(
                        "expression", ToolParamKind.STRING, maxLength = 32,
                        allowedValues = EXPRESSIONS, note = "表情枚举",
                    ),
                    ToolParamSpec("hold_ms", ToolParamKind.NUMBER, required = false, min = 0.0, max = 10_000.0),
                ),
            ),
            ActionTool(
                name = "set_mood_and_goal",
                description = "更新心情与目标文案（只改状态与角标）。",
                permission = ToolPermission.READ_ONLY,
                timeoutMs = 1_000L,
                idempotent = true,
                idempotencyNote = "同一心情/目标重复设置结果相同。",
                params = listOf(
                    ToolParamSpec("mood", ToolParamKind.STRING, maxLength = 16, allowedValues = MOODS),
                    ToolParamSpec("goal_text", ToolParamKind.STRING, required = false, maxLength = 40),
                ),
            ),

            ActionTool(
                name = MOVE,
                description = "按相对位移移动：distance_m 正数前进、负数后退；可带小角度转向。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 10_000L,
                idempotent = false,
                idempotencyNote = "相对位移：重复执行会继续移动，绝不能重放。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("distance_m", ToolParamKind.NUMBER, min = -2.0, max = 2.0, note = "米"),
                    ToolParamSpec("angle_deg", ToolParamKind.NUMBER, required = false, min = -180.0, max = 180.0, note = "度"),
                    ToolParamSpec("speed_mps", ToolParamKind.NUMBER, required = false, min = 0.02, max = 0.25, note = "米/秒"),
                ),
            ),
            ActionTool(
                name = TURN,
                description = "原地转向指定角度。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 8_000L,
                idempotent = false,
                idempotencyNote = "相对转向：重复执行会继续转，不能重放。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("angle_deg", ToolParamKind.NUMBER, min = -180.0, max = 180.0),
                ),
            ),
            ActionTool(
                name = STOP,
                description = "立即停止全部运动。安全方向，闸门永不因 armed/STOP 锁存而拒绝。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 2_000L,
                idempotent = true,
                idempotencyNote = "已停止时再停止无副作用。",
                producesMotion = true,
            ),
            ActionTool(
                name = START_MAPPING,
                description = "开始建图（底盘会原地扫描）。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 60_000L,
                idempotent = false,
                idempotencyNote = "重复开始可能产生第二个扫描任务，执行器必须去重。",
                producesMotion = true,
            ),
            ActionTool(
                name = STOP_MAPPING,
                description = "停止建图。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "已停止时重复停止无副作用。",
                producesMotion = true,
            ),
            ActionTool(
                name = START_EXPLORATION,
                description = "开始探索未知区域。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 60_000L,
                idempotent = false,
                idempotencyNote = "重复开始可能产生两个探索目标，执行器必须去重。",
                producesMotion = true,
            ),
            ActionTool(
                name = STOP_EXPLORATION,
                description = "停止探索并保持当前位姿。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "已停止时重复停止无副作用。",
                producesMotion = true,
            ),
            ActionTool(
                name = RETURN_HOME,
                description = "回到记录的起点。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 60_000L,
                idempotent = true,
                idempotencyNote = "同一目标重复规划结果一致，执行器负责合并进行中的任务。",
                producesMotion = true,
            ),
            ActionTool(
                name = "navigate_to_point",
                description = "导航到世界坐标点。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 60_000L,
                idempotent = true,
                idempotencyNote = "同一目标重复调用结果一致。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("x", ToolParamKind.NUMBER, min = -100.0, max = 100.0, note = "米"),
                    ToolParamSpec("y", ToolParamKind.NUMBER, min = -100.0, max = 100.0, note = "米"),
                ),
            ),
            ActionTool(
                name = "navigate_to_landmark",
                description = "导航到视觉标注过的地标。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 60_000L,
                idempotent = true,
                idempotencyNote = "同一地标重复调用结果一致。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("label", ToolParamKind.STRING, maxLength = 64),
                ),
            ),
            ActionTool(
                name = GIMBAL_LOOK,
                description = "云台转到绝对偏航角。本机云台没有物理俯仰轴，参数只有 yaw_deg；" +
                    "带俯仰角的调用会被注册表以 UNKNOWN_PARAM 拒绝，不静默钳位、不当作 0。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "绝对目标，重复调用结果相同。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("yaw_deg", ToolParamKind.NUMBER, min = -180.0, max = 180.0, note = "度，左正"),
                ),
            ),
            ActionTool(
                name = GIMBAL_SCAN,
                description = "云台环视一圈。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 20_000L,
                idempotent = false,
                idempotencyNote = "重复触发会再扫一圈。",
                producesMotion = true,
            ),
            ActionTool(
                name = GIMBAL_TRACK_TARGET,
                description = "云台跟随指定视觉目标（只走偏航，没有物理俯仰轴）。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "同一目标的跟踪请求重复提交结果一致。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("label", ToolParamKind.STRING, maxLength = 64, note = "视觉目标标签"),
                ),
            ),
            ActionTool(
                name = GIMBAL_RECENTER,
                description = "云台回中。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "已回中时重复回中无副作用。",
                producesMotion = true,
            ),
            ActionTool(
                name = "track_person",
                description = "开启/关闭跟随指定目标（视觉追踪）。",
                permission = ToolPermission.REQUIRES_ARMED,
                timeoutMs = 5_000L,
                idempotent = true,
                idempotencyNote = "按 enable 设置开关，重复设置结果相同。",
                producesMotion = true,
                params = listOf(
                    ToolParamSpec("enable", ToolParamKind.BOOLEAN),
                ),
            ),

            forbidden(
                name = "arm_motion",
                description = "切换运动授权。运动许可只能在进程内签发，AI 不得调用。",
                params = listOf(ToolParamSpec("enable", ToolParamKind.BOOLEAN)),
            ),
            forbidden(
                name = "set_control_authority",
                description = "改变控制权所有者。控制身份只能由运行时/人工决定。",
                params = listOf(ToolParamSpec("owner", ToolParamKind.STRING, maxLength = 64)),
            ),
            forbidden(
                name = "set_safety_limits",
                description = "修改安全限值（速度/距离/超时）。",
                params = listOf(
                    ToolParamSpec("max_speed_mps", ToolParamKind.NUMBER, min = 0.01, max = 1.0),
                    ToolParamSpec("max_distance_m", ToolParamKind.NUMBER, min = 0.01, max = 10.0),
                ),
            ),
            forbidden(name = "calibrate_motion", description = "运行运动标定。"),
            forbidden(name = "save_calibration", description = "保存标定参数。可能误写现场标定，AI 不得调用。"),
            forbidden(name = "flash_firmware", description = "刷写 ESP 固件。"),
            forbidden(name = "erase_map", description = "删除命名地图。"),
        )

        private val EXPRESSIONS = setOf(
            "IDLE", "ATTENTIVE", "TRACKING", "THINKING", "CURIOUS", "DISCOVERY", "CONFUSED",
            "HAPPY", "EXCITED", "SLEEPY", "SEARCHING", "FOCUSED", "SUCCESS", "FAILED", "ALERT", "WAITING",
        )
        private val MOODS = setOf("CALM", "HAPPY", "CURIOUS", "FOCUSED", "ALERT", "CONFUSED", "TIRED")

        private fun forbidden(name: String, description: String, params: List<ToolParamSpec> = emptyList()) =
            ActionTool(
                name = name,
                description = description,
                permission = ToolPermission.FORBIDDEN_AUTONOMOUS,
                timeoutMs = 1_000L,
                idempotent = false,
                idempotencyNote = "禁止自主调用，没有可用的执行语义。",
                params = params,
            )
    }
}
