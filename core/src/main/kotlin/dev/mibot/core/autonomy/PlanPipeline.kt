package dev.mibot.core.autonomy

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * 结构化计划的**解析与校验**（`LLM-PLAN/1` 的唯一实现）。
 * [LlmPlanner] 的同步路径与 [TieredLlmPlanner] 的云/端分层路径共用它，
 * 保证「解析失败绝不执行」在两条链路上是同一套规则。
 */
internal object PlanParsing {

    fun parse(text: String, config: LlmPlannerConfig, registry: ActionToolRegistry): ParsedPlan {
        if (text.isBlank()) return ParsedPlan.Invalid(PlanInvalidCode.BLANK, "空响应")
        if (text.length > config.maxResponseChars) {
            return ParsedPlan.Invalid(
                PlanInvalidCode.TOO_LONG, "响应 ${text.length} 字符超过上限 ${config.maxResponseChars}",
            )
        }
        val root = try {
            JsonParser.parseString(text.trim())
        } catch (e: Exception) {
            return ParsedPlan.Invalid(PlanInvalidCode.BAD_JSON, e.message ?: "JSON 解析失败")
        }
        if (!root.isJsonObject) {
            return ParsedPlan.Invalid(PlanInvalidCode.NOT_OBJECT, "根节点不是对象")
        }
        val obj = root.asJsonObject

        obj.booleanFlag("finish")?.let { if (it) return ParsedPlan.Finish(reason(obj.get("reason"), config)) }
        obj.booleanFlag("refuse")?.let { if (it) return ParsedPlan.Refuse(reason(obj.get("reason"), config)) }

        val toolElement = obj.get("tool")
        val tool = if (toolElement != null && toolElement.isJsonPrimitive && toolElement.asJsonPrimitive.isString) {
            toolElement.asString.trim()
        } else {
            return ParsedPlan.Invalid(PlanInvalidCode.EMPTY_PLAN, "计划缺少字符串 tool 字段")
        }
        if (tool.isEmpty()) return ParsedPlan.Invalid(PlanInvalidCode.EMPTY_PLAN, "tool 为空")
        val def = registry.tool(tool)
            ?: return ParsedPlan.Invalid(PlanInvalidCode.UNKNOWN_TOOL, "未注册的工具：$tool")
        if (def.permission == ToolPermission.FORBIDDEN_AUTONOMOUS) {
            return ParsedPlan.Invalid(PlanInvalidCode.FORBIDDEN_TOOL, "禁止自主调用的工具：$tool")
        }

        val args = mutableMapOf<String, Any?>()
        val argsElement = obj.get("args")
        if (argsElement != null && !argsElement.isJsonNull) {
            if (!argsElement.isJsonObject) {
                return ParsedPlan.Invalid(PlanInvalidCode.BAD_ARGS, "args 必须是 JSON 对象")
            }
            val objArgs: JsonObject = argsElement.asJsonObject
            for ((key, value) in objArgs.entrySet()) {
                when {
                    value == null || value.isJsonNull -> args[key] = null
                    value.isJsonPrimitive -> {
                        val primitive = value.asJsonPrimitive
                        when {
                            primitive.isBoolean -> args[key] = primitive.asBoolean
                            primitive.isNumber -> {
                                val number = primitive.asDouble
                                if (!number.isFinite()) {
                                    return ParsedPlan.Invalid(
                                        PlanInvalidCode.NON_FINITE, "参数 $key 不是有限数值",
                                    )
                                }
                                args[key] = number
                            }
                            else -> args[key] = primitive.asString
                        }
                    }
                    else -> return ParsedPlan.Invalid(
                        PlanInvalidCode.BAD_ARGS, "参数 $key 不是标量（不允许对象/数组）",
                    )
                }
            }
        }

        return when (val validation = registry.validate(ToolCall(tool, args))) {
            is ToolValidation.Ok -> ParsedPlan.Act(
                ToolCall(tool, validation.normalized), reason(obj.get("rationale"), config),
            )
            is ToolValidation.Invalid -> ParsedPlan.Invalid(
                PlanInvalidCode.PARAM, "${validation.code}: ${validation.detail}",
            )
        }
    }

    private fun reason(element: JsonElement?, config: LlmPlannerConfig): String {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) return ""
        val raw = element.asString
        val cleaned = raw.filter { it >= ' ' }.trim()
        return if (cleaned.length <= config.maxReasonChars) cleaned else cleaned.substring(0, config.maxReasonChars)
    }

    private fun JsonObject.booleanFlag(name: String): Boolean? {
        val element = get(name) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive: JsonPrimitive = element.asJsonPrimitive
        return if (primitive.isBoolean) primitive.asBoolean else null
    }
}

/**
 * 提示词与结构化输出约束的组装（`LLM-PLAN/1`）。
 *
 * 快照以 `BRAIN-CTX/1` 最小 JSON 注入：未知字段是 `null`（不是 0），雷达缺失回波同样是 `null`；
 * 体积超限时按 [VehicleEnvironmentSnapshot.toMinimalJson] 的固定顺序裁剪可选块，
 * 底盘 armed/stopLatched、位姿、电量与链路永不裁掉。
 */
internal object PlanPrompts {

    fun build(
        snapshot: VehicleEnvironmentSnapshot,
        history: LoopHistory,
        registry: ActionToolRegistry,
        config: LlmPlannerConfig,
    ): LlmPlanRequest {
        val toolNames = registry.tools
            .filter { it.permission != ToolPermission.FORBIDDEN_AUTONOMOUS }
            .map { it.name }
        val system = buildString {
            append(config.systemPrompt.trim())
            append("\n\n可用工具（只能从中选择，禁止自主调用的工具不会出现在这里）：\n")
            append(buildToolCatalog(registry))
        }
        val user = buildString {
            append("环境快照（BRAIN-CTX/1 最小 JSON）：\n")
            append(snapshotJson(snapshot, config.maxSnapshotBytes))
            append("\n最近动作：")
            val actions = history.lastActions(6)
            if (actions.isEmpty()) append(" 无")
            else {
                append('\n')
                for (step in actions) {
                    append("- `").append(step.index).append("` ").append(step.tool)
                    if (step.args.isNotEmpty()) append(' ').append(step.args)
                    append('\n')
                }
            }
            append("\n最近闸门拒绝：")
            if (history.rejections.isEmpty()) append(" 无")
            else append(' ').append(history.rejections.takeLast(6).joinToString(","))
            append("\n\n只输出一个 JSON 计划对象，不要输出解释性文字。")
        }
        return LlmPlanRequest(
            systemPrompt = system,
            userPrompt = user,
            grammar = LlmPlanContract.PLAN_GBNF,
            jsonSchema = LlmPlanContract.PLAN_JSON_SCHEMA,
            toolNames = toolNames,
            maxResponseChars = config.maxResponseChars,
            correlationId = "plan-${snapshot.capturedAtMs}-${history.actions.size}",
        )
    }

    private fun snapshotJson(snapshot: VehicleEnvironmentSnapshot, maxBytes: Int): String = try {
        snapshot.toMinimalJson(maxBytes)
    } catch (e: IllegalArgumentException) {
        snapshot.toMinimalJson()
    }

    private fun buildToolCatalog(registry: ActionToolRegistry): String =
        registry.tools
            .filter { it.permission != ToolPermission.FORBIDDEN_AUTONOMOUS }
            .joinToString("\n") { tool ->
                val params = tool.params.joinToString(", ") { spec ->
                    buildString {
                        append(spec.name).append(':').append(spec.kind.name.lowercase())
                        if (spec.required) append("!") else append("?")
                        if (spec.kind == ToolParamKind.NUMBER && spec.min != null && spec.max != null) {
                            append('[').append(spec.min).append(',').append(spec.max).append(']')
                        }
                        if (spec.allowedValues != null) append(spec.allowedValues)
                    }
                }
                "- ${tool.name}($params) — ${tool.description}"
            }
}
