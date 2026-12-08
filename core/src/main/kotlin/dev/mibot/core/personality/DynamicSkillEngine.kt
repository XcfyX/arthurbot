package dev.mibot.core.personality

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import dev.mibot.core.state.FaceExpression
import kotlin.math.abs

/**
 * 机器人“自己给自己加功能”的双层自扩展引擎：
 * - Layer 1 ([SelfCreatedSkill])：由大模型自主创建/修改/启停的声明式复合技能与自动化习惯，
 *   全部由白名单原子步骤编排，当场生效、持久化到本地，且永远无法绕过底盘安全护栏与晚间勿扰。
 * - Layer 2 ([FeatureWish])：当机器人想要超出当前原子能力的新功能（如查天气、放歌、新外设）时，
 *   自主登记到底层能力愿望单，供用户与开发者审阅后接入。
 */
enum class SkillTriggerKind {
    MANUAL_OR_VOICE,
    ON_PERSON_RETURN,
    ON_SITUATION,
    ON_TIME_OF_DAY,
    ON_BORED,
}

data class SkillTrigger(
    val kind: SkillTriggerKind = SkillTriggerKind.MANUAL_OR_VOICE,
    /** 语音口令关键词（MANUAL_OR_VOICE） */
    val phrase: String? = null,
    /** 触发的具身状态（ON_SITUATION），如 LIFTED_OR_TILTED / CONFINED_OR_COVERED / CHARGING */
    val situation: BodySituation? = null,
    /** 触发小时（ON_TIME_OF_DAY，0..23） */
    val hourOfDay: Int? = null,
    /** 冷却时间（秒），防止反复刷触发 */
    val cooldownSeconds: Int = 300,
)

enum class AtomicStepKind {
    SPEAK,
    EXPRESSION,
    /** 严格仅偏航（yaw），飞利浦云台无俯仰轴，限幅 ±90° */
    GIMBAL_YAW,
    GIMBAL_RECENTER,
    GIMBAL_SCAN,
    MOVE_CM,
    TURN_DEG,
    GOTO_LANDMARK,
    OBSERVE_SCENE,
    WAIT_SEC,
    WRITE_MEMORY,
}

data class SkillStep(
    val kind: AtomicStepKind,
    val text: String? = null,
    val expression: FaceExpression? = null,
    val numberValue: Double? = null,
)

data class SelfCreatedSkill(
    val id: String,
    val name: String,
    val description: String,
    val trigger: SkillTrigger = SkillTrigger(),
    val steps: List<SkillStep>,
    val enabled: Boolean = true,
    val createdBy: String = "self",
    val createdAtMs: Long = 0L,
    val lastTriggeredAtMs: Long = 0L,
    val runCount: Int = 0,
)

data class FeatureWish(
    val id: String,
    val title: String,
    val motivation: String,
    val desiredCapability: String,
    val createdAtMs: Long,
    val status: String = "PROPOSED",
)

data class DynamicSkillState(
    val skills: List<SelfCreatedSkill> = emptyList(),
    val wishes: List<FeatureWish> = emptyList(),
    val customExpressions: List<dev.mibot.core.behavior.CustomFaceExpression> = emptyList(),
    val customShows: List<dev.mibot.core.behavior.CustomEmbodiedShow> = emptyList(),
)

sealed interface SkillUpsertResult {
    data class Accepted(val skill: SelfCreatedSkill) : SkillUpsertResult
    data class Rejected(val reason: String) : SkillUpsertResult
}

class DynamicSkillEngine(
    initial: DynamicSkillState = DynamicSkillState(),
    private val maxSkills: Int = 32,
    private val maxStepsPerSkill: Int = 8,
    private val maxWishes: Int = 40,
    private val maxCustomExpressions: Int = 24,
) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private var state: DynamicSkillState = initial

    init {
        dev.mibot.core.behavior.CustomExpressionRegistry.syncAll(initial.customExpressions)
    }

    @Synchronized
    fun snapshot(): DynamicSkillState = state

    @Synchronized
    fun toJson(): String = gson.toJson(state)

    @Synchronized
    fun loadFromJson(json: String): Boolean = runCatching {
        val parsed = gson.fromJson(json, DynamicSkillState::class.java) ?: return false
        val exprs = (parsed.customExpressions ?: emptyList()).takeLast(maxCustomExpressions)
        val shows = (parsed.customShows ?: emptyList()).takeLast(maxCustomExpressions)
        state = parsed.copy(
            skills = (parsed.skills ?: emptyList()).take(maxSkills),
            wishes = (parsed.wishes ?: emptyList()).takeLast(maxWishes),
            customExpressions = exprs,
            customShows = shows,
        )
        dev.mibot.core.behavior.CustomExpressionRegistry.syncAll(exprs)
        true
    }.getOrDefault(false)

    @Synchronized
    fun upsertShow(show: dev.mibot.core.behavior.CustomEmbodiedShow, nowMs: Long): dev.mibot.core.behavior.CustomEmbodiedShow? {
        val normId = show.id.trim().lowercase().replace(Regex("[^a-z0-9_\\-]"), "_").take(36)
        val cleanName = show.name.trim().take(24)
        if (normId.isBlank() || cleanName.isBlank()) return null
        val existing = state.customShows.firstOrNull { it.id == normId }
        val clean = show.copy(
            id = normId,
            name = cleanName,
            description = show.description.trim().take(120),
            gimbalYawsDeg = show.gimbalYawsDeg.take(6).map { it.coerceIn(-90.0, 90.0) },
            moveStepsCm = show.moveStepsCm.take(4).map { it.coerceIn(-20.0, 20.0) },
            melody = show.melody.take(12),
            vectorProps = show.vectorProps.take(5),
            createdAtMs = existing?.createdAtMs ?: nowMs,
        )
        val next = if (existing != null) {
            state.customShows.map { if (it.id == normId) clean else it }
        } else {
            (state.customShows + clean).takeLast(maxCustomExpressions)
        }
        state = state.copy(customShows = next)
        return clean
    }

    @Synchronized
    fun removeShow(id: String): Boolean {
        val key = id.trim().lowercase()
        val next = state.customShows.filterNot { it.id.equals(key, ignoreCase = true) }
        if (next.size == state.customShows.size) return false
        state = state.copy(customShows = next)
        return true
    }

    @Synchronized
    fun findShowById(id: String): dev.mibot.core.behavior.CustomEmbodiedShow? =
        state.customShows.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    @Synchronized
    fun matchShowByVoice(input: String): dev.mibot.core.behavior.CustomEmbodiedShow? {
        val norm = input.trim()
        if (norm.isBlank()) return null
        return state.customShows.firstOrNull { s ->
            (!s.triggerPhrase.isNullOrBlank() && norm.contains(s.triggerPhrase.trim(), ignoreCase = true)) ||
                (norm.contains("表演") && norm.contains(s.name, ignoreCase = true))
        }
    }

    @Synchronized
    fun idleShows(): List<dev.mibot.core.behavior.CustomEmbodiedShow> =
        state.customShows.filter { it.useInIdle }

    @Synchronized
    fun upsertExpression(expr: dev.mibot.core.behavior.CustomFaceExpression, nowMs: Long): dev.mibot.core.behavior.CustomFaceExpression? {
        val normId = expr.id.trim().lowercase().replace(Regex("[^a-z0-9_\\-]"), "_").take(36)
        val cleanName = expr.name.trim().take(24)
        if (normId.isBlank() || cleanName.isBlank()) return null
        val existing = state.customExpressions.firstOrNull { it.id == normId }
        val clean = expr.copy(
            id = normId,
            name = cleanName,
            description = expr.description.trim().take(100),
            createdAtMs = existing?.createdAtMs ?: nowMs,
        )
        val next = if (existing != null) {
            state.customExpressions.map { if (it.id == normId) clean else it }
        } else {
            (state.customExpressions + clean).takeLast(maxCustomExpressions)
        }
        state = state.copy(customExpressions = next)
        dev.mibot.core.behavior.CustomExpressionRegistry.syncAll(next)
        return clean
    }

    @Synchronized
    fun removeExpression(id: String): Boolean {
        val key = id.trim().lowercase()
        val next = state.customExpressions.filterNot { it.id.equals(key, ignoreCase = true) }
        if (next.size == state.customExpressions.size) return false
        state = state.copy(customExpressions = next)
        dev.mibot.core.behavior.CustomExpressionRegistry.syncAll(next)
        return true
    }

    @Synchronized
    fun upsertSkill(skill: SelfCreatedSkill, nowMs: Long): SkillUpsertResult {
        validateSkill(skill)?.let { return SkillUpsertResult.Rejected(it) }
        val normalizedId = skill.id.trim().lowercase().replace(Regex("[^a-z0-9_\\-]"), "_").take(40)
        if (normalizedId.isBlank()) return SkillUpsertResult.Rejected("技能 ID 无效")
        val existing = state.skills.firstOrNull { it.id == normalizedId }
        if (existing == null && state.skills.size >= maxSkills) {
            return SkillUpsertResult.Rejected("自创技能数量已达上限（$maxSkills）")
        }
        val clean = skill.copy(
            id = normalizedId,
            name = skill.name.trim().take(32),
            description = skill.description.trim().take(120),
            createdAtMs = existing?.createdAtMs ?: nowMs,
            lastTriggeredAtMs = existing?.lastTriggeredAtMs ?: 0L,
            runCount = existing?.runCount ?: 0,
        )
        val next = if (existing != null) {
            state.skills.map { if (it.id == normalizedId) clean else it }
        } else {
            state.skills + clean
        }
        state = state.copy(skills = next)
        return SkillUpsertResult.Accepted(clean)
    }

    @Synchronized
    fun removeSkill(skillId: String): Boolean {
        val next = state.skills.filterNot { it.id == skillId }
        if (next.size == state.skills.size) return false
        state = state.copy(skills = next)
        return true
    }

    @Synchronized
    fun setSkillEnabled(skillId: String, enabled: Boolean): Boolean {
        var found = false
        val next = state.skills.map {
            if (it.id == skillId) {
                found = true
                it.copy(enabled = enabled)
            } else it
        }
        if (found) state = state.copy(skills = next)
        return found
    }

    @Synchronized
    fun findById(skillId: String): SelfCreatedSkill? = state.skills.firstOrNull { it.id == skillId && it.enabled }

    @Synchronized
    fun matchVoiceTrigger(userInput: String, nowMs: Long): SelfCreatedSkill? {
        val normalized = userInput.trim()
        if (normalized.isEmpty()) return null
        return state.skills.firstOrNull { skill ->
            skill.enabled &&
                skill.trigger.kind == SkillTriggerKind.MANUAL_OR_VOICE &&
                !skill.trigger.phrase.isNullOrBlank() &&
                normalized.contains(skill.trigger.phrase.trim(), ignoreCase = true) &&
                cooldownReady(skill, nowMs)
        }
    }

    @Synchronized
    fun matchAutoTrigger(
        situation: BodySituation,
        personReturned: Boolean,
        hourOfDay: Int,
        bored: Boolean,
        nowMs: Long,
    ): SelfCreatedSkill? {
        return state.skills.firstOrNull { skill ->
            if (!skill.enabled || !cooldownReady(skill, nowMs)) return@firstOrNull false
            when (skill.trigger.kind) {
                SkillTriggerKind.MANUAL_OR_VOICE -> false
                SkillTriggerKind.ON_PERSON_RETURN -> personReturned
                SkillTriggerKind.ON_SITUATION -> skill.trigger.situation == situation
                SkillTriggerKind.ON_TIME_OF_DAY -> skill.trigger.hourOfDay == hourOfDay
                SkillTriggerKind.ON_BORED -> bored
            }
        }
    }

    @Synchronized
    fun markTriggered(skillId: String, nowMs: Long) {
        state = state.copy(
            skills = state.skills.map {
                if (it.id == skillId) it.copy(lastTriggeredAtMs = nowMs, runCount = it.runCount + 1) else it
            },
        )
    }

    @Synchronized
    fun proposeFeatureWish(
        title: String,
        motivation: String,
        desiredCapability: String,
        nowMs: Long,
    ): FeatureWish? {
        val cleanTitle = title.trim().take(48)
        val cleanMotivation = motivation.trim().take(160)
        val cleanCap = desiredCapability.trim().take(160)
        if (cleanTitle.isBlank() || cleanCap.isBlank()) return null
        val duplicate = state.wishes.firstOrNull { it.title.equals(cleanTitle, ignoreCase = true) }
        if (duplicate != null) return duplicate
        val wish = FeatureWish(
            id = "wish_${nowMs}_${state.wishes.size + 1}",
            title = cleanTitle,
            motivation = cleanMotivation,
            desiredCapability = cleanCap,
            createdAtMs = nowMs,
        )
        state = state.copy(wishes = (state.wishes + wish).takeLast(maxWishes))
        return wish
    }

    private fun cooldownReady(skill: SelfCreatedSkill, nowMs: Long): Boolean {
        if (skill.lastTriggeredAtMs <= 0L) return true
        val cdMs = skill.trigger.cooldownSeconds.coerceIn(10, 86_400) * 1000L
        return nowMs - skill.lastTriggeredAtMs >= cdMs
    }

    private fun validateSkill(skill: SelfCreatedSkill): String? {
        if (skill.name.isBlank()) return "技能名称不能为空"
        if (skill.steps.isEmpty()) return "技能至少包含 1 个步骤"
        if (skill.steps.size > maxStepsPerSkill) return "单技能最多 $maxStepsPerSkill 步"
        if (skill.trigger.kind == SkillTriggerKind.ON_TIME_OF_DAY && skill.trigger.hourOfDay !in 0..23) {
            return "定时触发小时必须在 0..23"
        }
        for (step in skill.steps) {
            when (step.kind) {
                AtomicStepKind.SPEAK -> if (step.text.isNullOrBlank() || step.text.length > 200) {
                    return "SPEAK 文本需在 1..200 字内"
                }
                AtomicStepKind.EXPRESSION -> if (step.expression == null) return "EXPRESSION 必须指定有效表情"
                AtomicStepKind.GIMBAL_YAW -> {
                    val v = step.numberValue ?: return "GIMBAL_YAW 缺少角度"
                    if (!v.isFinite() || abs(v) > 90.0) return "云台偏航角必须在 ±90° 内"
                }
                AtomicStepKind.GIMBAL_RECENTER, AtomicStepKind.GIMBAL_SCAN -> Unit
                AtomicStepKind.MOVE_CM -> {
                    val v = step.numberValue ?: return "MOVE_CM 缺少距离"
                    if (!v.isFinite() || abs(v) !in 3.0..100.0) return "单步移动距离必须在 3..100cm 内"
                }
                AtomicStepKind.TURN_DEG -> {
                    val v = step.numberValue ?: return "TURN_DEG 缺少角度"
                    if (!v.isFinite() || abs(v) !in 5.0..180.0) return "单步转向角度必须在 5..180° 内"
                }
                AtomicStepKind.GOTO_LANDMARK -> if (step.text.isNullOrBlank() || step.text.length > 40) {
                    return "GOTO_LANDMARK 必须指定有效点位名"
                }
                AtomicStepKind.OBSERVE_SCENE -> Unit
                AtomicStepKind.WAIT_SEC -> {
                    val v = step.numberValue ?: return "WAIT_SEC 缺少时长"
                    if (!v.isFinite() || v !in 1.0..30.0) return "单步等待必须在 1..30 秒内"
                }
                AtomicStepKind.WRITE_MEMORY -> if (step.text.isNullOrBlank() || step.text.length > 160) {
                    return "WRITE_MEMORY 内容需在 1..160 字内"
                }
            }
        }
        return null
    }
}
