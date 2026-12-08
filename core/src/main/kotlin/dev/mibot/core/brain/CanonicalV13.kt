package dev.mibot.core.brain

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.mibot.core.autonomy.ActionToolRegistry
import dev.mibot.core.autonomy.ToolCall
import dev.mibot.core.autonomy.ToolValidation
import dev.mibot.core.skills.Skill
import kotlin.math.PI

/**
 * canonical 词表版本。[V12] 是运行时默认（冻结资产 `SKILL_SET_FROZEN_V12.json` + `mibot_canonical_v12.gbnf`）；
 * [V13] 是本次新增的**加法**版本，只由一份新建的 v1.3 契约三元组启用。
 *
 * 为什么需要显式版本：v1.3 把旧四个观测名（look / look_direction / detect_person / detect_object）
 * 正式退役，收敛到 `gimbal_*` + `observe_scene`（"一套功能只留一条活路"）。退役不能悄悄发生在
 * v1.2 上——v1.2 资产仍然被认证、仍被 `LocalBrainProvider` 加载，它的解码结论必须逐字节不变。
 */
enum class CanonicalVocabulary {
    V12, V13;

    val isV13: Boolean get() = this == V13
}

/**
 * canonical **v1.3** 的唯一词表补充：五个新技能。
 *
 * ## 参数 schema 只有一个来源
 * 注册表（[ActionToolRegistry]）已经是这些工具参数面的真值；v1.3 不再写第二份范围表，而是把
 * `args` 对象原样交给 `ActionToolRegistry.validate`。缺参、多参、显式 null、错类型、越界、
 * 字符串超长全部沿用注册表的结论（[ToolErrorCode]），因此注册表与解码器不会再各自漂移。
 *
 * 名字也刻意与注册表**完全相同**（`gimbal_look_at` 等），这样跨层守卫可以按"同名即镜像"检查，
 * 不需要维护第二张名称映射表。
 *
 * ## 安全边界没有变化
 * 这里只做协议/参数校验，不授予任何执行权：`CanonicalDecision.action` 仍只投影成 [Skill]，
 * 真正的 STOP 锁存、epoch、permit、软限位与超时都在 Runtime / SafetyValidator / GazeService 里。
 */
object CanonicalV13 {
    /**
     * v1.3 新增的五个技能。注册表里它们是 REQUIRES_ARMED（云台四件）与 READ_ONLY（observe_scene），
     * 但解码层只关心参数面。
     */
    val SKILLS: List<String> = listOf(
        ActionToolRegistry.GIMBAL_LOOK,
        ActionToolRegistry.GIMBAL_SCAN,
        ActionToolRegistry.GIMBAL_TRACK_TARGET,
        ActionToolRegistry.GIMBAL_RECENTER,
        "observe_scene",
    )

    /** v1.3 起退休的四个观测名：在 v1.3 载荷里它们是**未知技能**，不是"暂不支持"。 */
    val RETIRED_OBSERVATION_SKILLS: Set<String> =
        setOf("look", "look_direction", "detect_person", "detect_object")

    /** 参数面的唯一来源。`ActionToolRegistry()` 的默认构造即完整工具集，这里只读不写。 */
    private val registry = ActionToolRegistry()

    fun handles(skill: String): Boolean = skill in SKILLS

    /** 通过全部参数校验返回 null；否则返回可读原因（错误码 + 注册表原文）。 */
    fun validate(skill: String, args: Map<String, Any?>): String? =
        when (val verdict = registry.validate(ToolCall(skill, args))) {
            is ToolValidation.Ok -> null
            is ToolValidation.Invalid -> "${verdict.code}: ${verdict.detail}"
        }

    /**
     * `args` 的 JsonObject → 注册表要的原始类型。JSON null 在 [CanonicalDecisionJson] 的严格读取里
     * 已经被拒绝（"Unexpected JSON type"），所以这里不会出现 null 值。
     */
    fun arguments(args: JsonObject): Map<String, Any?> = args.entrySet().associate { (key, value) ->
        key to when {
            value !is JsonPrimitive -> null
            value.isBoolean -> value.asBoolean
            value.isNumber -> value.asBigDecimal
            else -> value.asString
        }
    }

    /**
     * 一个已通过参数校验的 v1.3 技能 → 现有 [Skill]。
     *
     * 刻意**不**要求 MockBody：云台与观测都不是底盘位移；也不在这里做能力裁剪（例如"云台未接线"），
     * 那属于执行层，必须带着原因报告而不是被解码层悄悄吞掉。
     */
    fun action(skill: String, args: JsonObject): Skill = when (skill) {
        ActionToolRegistry.GIMBAL_LOOK -> {
            // yaw_deg：度，左正。核心 Skill 用弧度，符号不变（正 = 向左 / CCW）。
            val deg = args.getAsJsonPrimitive("yaw_deg").asDouble
            Skill.GimbalLook(deg * PI / 180.0)
        }
        ActionToolRegistry.GIMBAL_SCAN -> Skill.GimbalScan
        ActionToolRegistry.GIMBAL_TRACK_TARGET -> Skill.GimbalTrack(args.get("label").asString)
        ActionToolRegistry.GIMBAL_RECENTER -> Skill.GimbalRecenter
        "observe_scene" -> Skill.ObserveScene(
            args.get("prompt")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString)
        else -> error("UNSUPPORTED canonical capability: $skill")
    }
}
