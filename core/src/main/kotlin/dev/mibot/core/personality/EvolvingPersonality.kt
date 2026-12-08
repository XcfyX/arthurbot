package dev.mibot.core.personality

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlin.math.exp

/**
 * 晚间勿扰配置：仅在设定夜间窗口内抑制机器人主动开口与自主运动，
 * 用户主动呼叫时仍可轻声回应。支持跨午夜时段（如 23:00–08:00）。
 */
data class NightQuietHours(
    val enabled: Boolean = true,
    val startHour: Int = 23,
    val endHour: Int = 8,
) {
    init {
        require(startHour in 0..23 && endHour in 0..23) { "小时必须在 0..23 之间" }
    }

    fun isQuietAt(hourOfDay: Int): Boolean {
        if (!enabled) return false
        val h = ((hourOfDay % 24) + 24) % 24
        return if (startHour == endHour) false
        else if (startHour < endHour) h in startHour until endHour
        else h >= startHour || h < endHour
    }
}

/**
 * 随时间慢速演化的性格特质（0..1）。
 * 初始种子设定为“聪明、有活力、好奇、有主见”，随后由真实互动与经历缓慢塑形。
 */
data class PersonalityTraits(
    val curiosity: Double = 0.82,
    val playfulness: Double = 0.74,
    val boldness: Double = 0.68,
    val chattiness: Double = 0.56,
    val warmth: Double = 0.72,
    val wit: Double = 0.68,
) {
    fun applyDeltas(deltas: Map<String, Double>, maxStep: Double = 0.05): PersonalityTraits {
        fun next(base: Double, key: String): Double {
            val d = deltas[key]?.takeIf { it.isFinite() }?.coerceIn(-maxStep, maxStep) ?: 0.0
            return (base + d).coerceIn(0.10, 0.98)
        }
        return PersonalityTraits(
            curiosity = next(curiosity, "curiosity"),
            playfulness = next(playfulness, "playfulness"),
            boldness = next(boldness, "boldness"),
            chattiness = next(chattiness, "chattiness"),
            warmth = next(warmth, "warmth"),
            wit = next(wit, "wit"),
        )
    }
}

/**
 * 连续动态情绪与内驱力状态机（Homeostasis，0..1）：
 * 让阿瑟有跨小时的情绪延续性，而不是每轮从零猜表情。
 */
data class DriveState(
    /** 社交渴望/孤独感：久无人互动时缓慢上升，互动后大幅下降。 */
    val loneliness: Double = 0.25,
    /** 探索欲：原地待久了会上升，探索/漫游后回落。 */
    val curiosityDrive: Double = 0.55,
    /** 情绪愉悦度：0=委屈烦躁, 0.5=平静, 1=非常开心。 */
    val valence: Double = 0.68,
    /** 精力水平：随连续活动略降，休息/充电时回升。 */
    val energy: Double = 0.80,
    val lastUserInteractionMs: Long = 0L,
    val lastUpdatedMs: Long = 0L,
) {
    fun tick(nowMs: Long, personVisible: Boolean, charging: Boolean): DriveState {
        if (lastUpdatedMs <= 0L) return copy(lastUpdatedMs = nowMs)
        val dtMin = ((nowMs - lastUpdatedMs).coerceIn(0L, 120L * 60_000L)) / 60_000.0
        if (dtMin < 0.05) return this
        val nextLoneliness = if (personVisible) {
            (loneliness - 0.004 * dtMin).coerceIn(0.05, 0.98)
        } else {
            (loneliness + 0.0035 * dtMin).coerceIn(0.05, 0.98)
        }
        val nextCuriosity = (curiosityDrive + 0.003 * dtMin).coerceIn(0.10, 0.98)
        // 情绪向 0.62 自然回归
        val nextValence = (valence + (0.62 - valence) * (0.015 * dtMin).coerceAtMost(0.3)).coerceIn(0.10, 0.98)
        val nextEnergy = if (charging) {
            (energy + 0.01 * dtMin).coerceIn(0.10, 1.0)
        } else {
            (energy - 0.001 * dtMin).coerceIn(0.15, 1.0)
        }
        return copy(
            loneliness = nextLoneliness,
            curiosityDrive = nextCuriosity,
            valence = nextValence,
            energy = nextEnergy,
            lastUpdatedMs = nowMs,
        )
    }

    fun onUserInteraction(nowMs: Long): DriveState = copy(
        loneliness = (loneliness - 0.35).coerceIn(0.05, 0.98),
        valence = (valence + 0.12).coerceIn(0.10, 0.98),
        lastUserInteractionMs = nowMs,
        lastUpdatedMs = nowMs,
    )

    fun onActionOutcome(success: Boolean, isExploration: Boolean, nowMs: Long): DriveState = copy(
        curiosityDrive = if (isExploration) (curiosityDrive - 0.18).coerceIn(0.10, 0.98) else curiosityDrive,
        valence = if (success) (valence + 0.04).coerceIn(0.10, 0.98) else (valence - 0.08).coerceIn(0.10, 0.98),
        energy = (energy - 0.02).coerceIn(0.15, 1.0),
        lastUpdatedMs = nowMs,
    )
}

/**
 * 跨轮短期工作记忆：记录前几轮阿瑟的想法、执行动作与未完意图，防止下次自唤醒“失忆”。
 */
data class WorkingMemoryItem(
    val timestampMs: Long,
    val trigger: String,
    val thought: String,
    val actionSummary: String? = null,
    val pendingIntent: String? = null,
)

/**
 * 本地定时提醒：阿瑟或主人可通过 set_reminder 设定，到点自动唤醒阿瑟播报/发微信。
 */
data class LocalReminder(
    val id: String,
    val fireAtMs: Long,
    val message: String,
    val notifyWechat: Boolean = true,
    val createdAtMs: Long,
)

/**
 * 主人口头/微信教给阿瑟的最高优先级硬规矩（如“晚上10点半后安静”“别钻床底下”），
 * 永久落盘并每轮直接注入 System Prompt，不会被普通记忆冲淡。
 */
data class UserRule(
    val id: String,
    val rule: String,
    val createdAtMs: Long,
)

/**
 * 每日夜间睡眠整理生成的精简日记。
 */
data class DailyDiaryEntry(
    val dateStr: String,
    val summary: String,
    val createdAtMs: Long,
)

/**
 * 主人宿舍作息统计画像（本地轻量滑动平均，不依赖外部日程）。
 */
data class RoutineProfile(
    val weekdayFirstSeenHourAvg: Double? = null,
    val weekdayLastSeenHourAvg: Double? = null,
    val weekendFirstSeenHourAvg: Double? = null,
    val sampleDays: Int = 0,
    val lastObservedDate: String? = null,
    val lastSleepConsolidationDate: String? = null,
    val lastDailyDigestDate: String? = null,
    val lastWeeklyDigestDate: String? = null,
)

/**
 * 隐式行为反馈计数器 + 作息分寸感自学习：
 * - 按时段（morning / afternoon / evening / late_night）统计主人对主动搭话的接受度；
 * - 某时段经常被打断/说安静时自动降低话痨度、音量倍率并拉长巡逻冷却，无需手动写死规则。
 */
data class BehaviorFeedbackStats(
    val proactivePositive: Int = 0,
    val proactiveNegative: Int = 0,
    val cooldownMultiplier: Double = 1.0,
    val bucketReceptivity: Map<String, Double> = emptyMap(),
) {
    fun receptivityForHour(hourOfDay: Int): Double =
        (bucketReceptivity[bucketForHour(hourOfDay)] ?: 1.0).coerceIn(0.25, 1.50)

    fun volumeScaleForHour(hourOfDay: Int): Double =
        (0.45 + 0.55 * receptivityForHour(hourOfDay)).coerceIn(0.45, 1.0)

    fun effectiveCooldownMultiplierForHour(hourOfDay: Int): Double {
        val rec = receptivityForHour(hourOfDay)
        return (cooldownMultiplier / rec).coerceIn(0.60, 4.5)
    }

    companion object {
        fun bucketForHour(hourOfDay: Int): String = when (((hourOfDay % 24) + 24) % 24) {
            in 6..11 -> "morning"
            in 12..17 -> "afternoon"
            in 18..22 -> "evening"
            else -> "late_night"
        }
    }
}

enum class MemoryCategory {
    USER_FACT,
    EPISODE,
    PLACE_OR_ITEM,
    SELF_REFLECTION,
}

data class MemoryEntry(
    val id: String,
    val category: MemoryCategory,
    val content: String,
    val importance: Int = 3,
    val createdAtMs: Long,
    val lastReferencedAtMs: Long = createdAtMs,
)

enum class PersonRole {
    OWNER,
    ROOMMATE,
    GUEST,
}

/**
 * 宿舍人物档案（主人 / 舍友 / 访客）：支持声纹、视觉特征、常待地标、喜好与雷区记录。
 */
data class PersonProfile(
    val id: String,
    val name: String,
    val role: PersonRole = PersonRole.ROOMMATE,
    val visualTraits: String? = null,
    val deskLandmark: String? = null,
    val preferences: String? = null,
    val taboo: String? = null,
    val affinity: Double = 0.55,
    val voiceEnrolled: Boolean = false,
    val photoEnrolled: Boolean = false,
    val interactionCount: Int = 0,
    val lastSeenAtMs: Long = 0L,
    val createdAtMs: Long = 0L,
)

/**
 * 舍友传话筒 / 留言板：舍友托阿瑟转告主人的消息，自动微信转达并在主人回宿舍时提醒。
 */
data class RelayMessage(
    val id: String,
    val fromPerson: String,
    val content: String,
    val createdAtMs: Long,
    val delivered: Boolean = false,
)

data class EvolvingPersonalityState(
    val name: String = "MiBot",
    val traits: PersonalityTraits = PersonalityTraits(),
    val drives: DriveState = DriveState(),
    val quirks: List<String> = emptyList(),
    val selfSummary: String = "我是一个住在宿舍里的聪明小机器人，对世界充满好奇，喜欢观察环境、自己找点乐子，也有自己的主意。",
    val userNickname: String? = null,
    val memories: List<MemoryEntry> = emptyList(),
    val workingMemory: List<WorkingMemoryItem> = emptyList(),
    val reminders: List<LocalReminder> = emptyList(),
    val userRules: List<UserRule> = emptyList(),
    val knownPeople: List<PersonProfile> = emptyList(),
    val relayMessages: List<RelayMessage> = emptyList(),
    val routineProfile: RoutineProfile = RoutineProfile(),
    val dailyDiaries: List<DailyDiaryEntry> = emptyList(),
    val feedbackStats: BehaviorFeedbackStats = BehaviorFeedbackStats(),
    val quietHours: NightQuietHours = NightQuietHours(),
    val totalInteractions: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/**
 * 本地持久性格与长期记忆仓库（纯 Kotlin，可序列化为 JSON 落盘，断网完全可用）。
 * 支持中文 2-gram + 关键词混合检索、模糊去重归并、跨轮工作记忆、连续内驱力与本地提醒。
 */
class PersonalityStore(
    initial: EvolvingPersonalityState = EvolvingPersonalityState(),
    private val maxMemories: Int = 200,
    private val maxQuirks: Int = 12,
    private val maxWorkingMemory: Int = 5,
    private val maxReminders: Int = 20,
) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private var state: EvolvingPersonalityState = initial

    @Synchronized
    fun snapshot(): EvolvingPersonalityState = state

    @Synchronized
    fun toJson(): String = gson.toJson(state)

    @Synchronized
    fun loadFromJson(json: String): Boolean = runCatching {
        val parsed = gson.fromJson(json, EvolvingPersonalityState::class.java) ?: return false
        state = parsed.copy(
            drives = parsed.drives ?: DriveState(),
            memories = (parsed.memories ?: emptyList()).takeLast(maxMemories),
            workingMemory = (parsed.workingMemory ?: emptyList()).takeLast(maxWorkingMemory),
            reminders = (parsed.reminders ?: emptyList()).takeLast(maxReminders),
            userRules = (parsed.userRules ?: emptyList()).takeLast(30),
            routineProfile = parsed.routineProfile ?: RoutineProfile(),
            dailyDiaries = (parsed.dailyDiaries ?: emptyList()).takeLast(30),
            feedbackStats = parsed.feedbackStats ?: BehaviorFeedbackStats(),
            knownPeople = (parsed.knownPeople ?: emptyList()).take(12),
            relayMessages = (parsed.relayMessages ?: emptyList()).takeLast(20),
            quirks = (parsed.quirks ?: emptyList()).filter { it.isNotBlank() }.distinct().takeLast(maxQuirks),
        )
        true
    }.getOrDefault(false)

    @Synchronized
    fun upsertPerson(
        name: String,
        role: PersonRole = PersonRole.ROOMMATE,
        visualTraits: String? = null,
        deskLandmark: String? = null,
        preferences: String? = null,
        taboo: String? = null,
        voiceEnrolled: Boolean? = null,
        photoEnrolled: Boolean? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): PersonProfile? {
        val cleanName = name.trim().take(20)
        if (cleanName.isBlank()) return null
        val existing = state.knownPeople.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
        val updated = if (existing != null) {
            existing.copy(
                role = role,
                visualTraits = visualTraits?.trim()?.take(100)?.takeIf { it.isNotBlank() } ?: existing.visualTraits,
                deskLandmark = deskLandmark?.trim()?.take(32)?.takeIf { it.isNotBlank() } ?: existing.deskLandmark,
                preferences = preferences?.trim()?.take(100)?.takeIf { it.isNotBlank() } ?: existing.preferences,
                taboo = taboo?.trim()?.take(100)?.takeIf { it.isNotBlank() } ?: existing.taboo,
                voiceEnrolled = voiceEnrolled ?: existing.voiceEnrolled,
                photoEnrolled = photoEnrolled ?: existing.photoEnrolled,
                lastSeenAtMs = nowMs,
            )
        } else {
            PersonProfile(
                id = "person_${nowMs}_${state.knownPeople.size + 1}",
                name = cleanName,
                role = role,
                visualTraits = visualTraits?.trim()?.take(100)?.takeIf { it.isNotBlank() },
                deskLandmark = deskLandmark?.trim()?.take(32)?.takeIf { it.isNotBlank() },
                preferences = preferences?.trim()?.take(100)?.takeIf { it.isNotBlank() },
                taboo = taboo?.trim()?.take(100)?.takeIf { it.isNotBlank() },
                voiceEnrolled = voiceEnrolled ?: false,
                photoEnrolled = photoEnrolled ?: false,
                lastSeenAtMs = nowMs,
                createdAtMs = nowMs,
            )
        }
        val nextList = if (existing != null) {
            state.knownPeople.map { if (it.id == existing.id) updated else it }
        } else {
            (state.knownPeople + updated).takeLast(12)
        }
        state = state.copy(knownPeople = nextList, updatedAtMs = nowMs)
        return updated
    }

    @Synchronized
    fun notePersonInteraction(speakerIdentity: String, nowMs: Long): PersonProfile? {
        val rmName = speakerIdentity.removePrefix("roommate:").trim()
        if (!speakerIdentity.startsWith("roommate:") || rmName.isBlank()) return null
        val existing = state.knownPeople.firstOrNull { it.name.equals(rmName, ignoreCase = true) } ?: return null
        val updated = existing.copy(
            interactionCount = existing.interactionCount + 1,
            affinity = (existing.affinity + 0.03).coerceIn(0.1, 1.0),
            lastSeenAtMs = nowMs,
        )
        state = state.copy(
            knownPeople = state.knownPeople.map { if (it.id == existing.id) updated else it },
            updatedAtMs = nowMs,
        )
        return updated
    }

    @Synchronized
    fun addRelayMessage(fromPerson: String, content: String, nowMs: Long): RelayMessage? {
        val cleanFrom = fromPerson.trim().ifBlank { "舍友" }.take(20)
        val cleanContent = content.trim().take(180)
        if (cleanContent.isBlank()) return null
        val msg = RelayMessage(
            id = "relay_${nowMs}_${state.relayMessages.size + 1}",
            fromPerson = cleanFrom,
            content = cleanContent,
            createdAtMs = nowMs,
            delivered = false,
        )
        state = state.copy(
            relayMessages = (state.relayMessages + msg).takeLast(20),
            updatedAtMs = nowMs,
        )
        return msg
    }

    @Synchronized
    fun pendingRelayMessages(): List<RelayMessage> = state.relayMessages.filterNot { it.delivered }

    @Synchronized
    fun markAllRelayMessagesDelivered(nowMs: Long): List<RelayMessage> {
        val pending = state.relayMessages.filterNot { it.delivered }
        if (pending.isEmpty()) return emptyList()
        state = state.copy(
            relayMessages = state.relayMessages.map { it.copy(delivered = true) },
            updatedAtMs = nowMs,
        )
        return pending
    }

    @Synchronized
    fun addUserRule(ruleText: String, nowMs: Long): UserRule? {
        val cleaned = ruleText.trim().take(100)
        if (cleaned.isBlank()) return null
        val dup = state.userRules.firstOrNull { it.rule.equals(cleaned, ignoreCase = true) }
        if (dup != null) return dup
        val item = UserRule(id = "rule_${nowMs}_${state.userRules.size + 1}", rule = cleaned, createdAtMs = nowMs)
        state = state.copy(userRules = (state.userRules + item).takeLast(30), updatedAtMs = nowMs)
        return item
    }

    @Synchronized
    fun removeUserRuleByKeyword(keyword: String, nowMs: Long): Int {
        val kw = keyword.trim()
        if (kw.isBlank()) return 0
        val next = state.userRules.filterNot { it.rule.contains(kw, ignoreCase = true) }
        val removed = state.userRules.size - next.size
        if (removed > 0) state = state.copy(userRules = next, updatedAtMs = nowMs)
        return removed
    }

    @Synchronized
    fun recordPresenceForRoutine(dateStr: String, hourOfDay: Int, isWeekend: Boolean, nowMs: Long) {
        val cur = state.routineProfile
        val alpha = 0.25
        val h = hourOfDay.toDouble()
        val isNewDay = cur.lastObservedDate != dateStr
        val next = if (isWeekend) {
            val first = if (isNewDay) {
                cur.weekendFirstSeenHourAvg?.let { it * (1 - alpha) + h * alpha } ?: h
            } else cur.weekendFirstSeenHourAvg
            cur.copy(
                weekendFirstSeenHourAvg = first,
                sampleDays = if (isNewDay) cur.sampleDays + 1 else cur.sampleDays,
                lastObservedDate = dateStr,
            )
        } else {
            val first = if (isNewDay) {
                cur.weekdayFirstSeenHourAvg?.let { it * (1 - alpha) + h * alpha } ?: h
            } else cur.weekdayFirstSeenHourAvg
            val last = cur.weekdayLastSeenHourAvg?.let { it * (1 - alpha) + h * alpha } ?: h
            cur.copy(
                weekdayFirstSeenHourAvg = first,
                weekdayLastSeenHourAvg = last,
                sampleDays = if (isNewDay) cur.sampleDays + 1 else cur.sampleDays,
                lastObservedDate = dateStr,
            )
        }
        state = state.copy(routineProfile = next, updatedAtMs = nowMs)
    }

    @Synchronized
    fun consolidateEpisodes(
        dateStr: String,
        nowMs: Long,
        extraHighlights: List<String> = emptyList(),
    ): DailyDiaryEntry? {
        if (state.routineProfile.lastSleepConsolidationDate == dateStr) return null
        val cutoff = nowMs - 24L * 3_600_000L
        val recentEpisodes = state.memories.filter { it.category == MemoryCategory.EPISODE && it.createdAtMs >= cutoff }
        val parts = mutableListOf<String>()
        if (recentEpisodes.isNotEmpty()) {
            parts += recentEpisodes.sortedByDescending { it.importance }.take(3).joinToString("；") { it.content }
        }
        parts += extraHighlights.map { it.trim() }.filter { it.isNotBlank() }.take(3)
        val summary = if (parts.isEmpty()) {
            "【阿瑟小记 $dateStr】今天宿舍安安静静的，我守在原地发呆眨眼，等你回来。"
        } else {
            "【阿瑟小记 $dateStr】" + parts.joinToString("；").take(190)
        }
        // 清理超过 3 天且重要度 <= 2 的低价值碎片 EPISODE，保持长期记忆高密度
        val pruneCutoff = nowMs - 3L * 24L * 3_600_000L
        val kept = state.memories.filterNot {
            it.category == MemoryCategory.EPISODE && it.importance <= 2 && it.lastReferencedAtMs < pruneCutoff
        }
        val diary = DailyDiaryEntry(dateStr = dateStr, summary = summary, createdAtMs = nowMs)
        val mergedMem = if (recentEpisodes.size >= 3) {
            val condensed = MemoryEntry(
                id = "mem_sleep_${nowMs}",
                category = MemoryCategory.SELF_REFLECTION,
                content = summary,
                importance = 4,
                createdAtMs = nowMs,
                lastReferencedAtMs = nowMs,
            )
            trimMemories(kept + condensed)
        } else kept
        state = state.copy(
            memories = mergedMem,
            dailyDiaries = (state.dailyDiaries.filterNot { it.dateStr == dateStr } + diary).takeLast(30),
            routineProfile = state.routineProfile.copy(lastSleepConsolidationDate = dateStr),
            updatedAtMs = nowMs,
        )
        return diary
    }

    /** 生成周日成长周报（汇总最近 7 天阿瑟日记、累计互动与新学到的本领）。 */
    @Synchronized
    fun buildWeeklyWechatDigest(
        dateStr: String,
        customExpressionCount: Int = 0,
        customShowCount: Int = 0,
        pinnedObjectCount: Int = 0,
    ): String? {
        if (state.routineProfile.lastWeeklyDigestDate == dateStr) return null
        val recent = state.dailyDiaries.takeLast(7)
        val highlights = if (recent.isEmpty()) {
            "这周大多在安静陪你，记住了不少你的习惯。"
        } else {
            recent.takeLast(4).joinToString("\n") { "• ${it.summary.take(65)}" }
        }
        return buildString {
            appendLine("📔 阿瑟成长周报（$dateStr）")
            appendLine("这周累计互动 ${state.totalInteractions} 次，手里已有 $customExpressionCount 个自创表情、$customShowCount 个小剧场，地图上记住 $pinnedObjectCount 件物品。")
            append(highlights)
        }.trim()
    }

    @Synchronized
    fun markWeeklyDigestSent(dateStr: String, nowMs: Long) {
        state = state.copy(
            routineProfile = state.routineProfile.copy(lastWeeklyDigestDate = dateStr),
            updatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun markDailyDigestSent(dateStr: String, nowMs: Long) {
        state = state.copy(
            routineProfile = state.routineProfile.copy(lastDailyDigestDate = dateStr),
            updatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun recordProactiveFeedback(positive: Boolean, nowMs: Long, hourOfDay: Int = 12) {
        val f = state.feedbackStats
        val bucket = BehaviorFeedbackStats.bucketForHour(hourOfDay)
        val curRec = f.bucketReceptivity[bucket] ?: 1.0
        val nextRec = if (positive) (curRec + 0.12).coerceIn(0.25, 1.50) else (curRec - 0.20).coerceIn(0.25, 1.50)
        val nextBuckets = f.bucketReceptivity.toMutableMap().apply { put(bucket, nextRec) }
        val next = if (positive) {
            f.copy(
                proactivePositive = f.proactivePositive + 1,
                cooldownMultiplier = (f.cooldownMultiplier * 0.90).coerceIn(0.65, 3.0),
                bucketReceptivity = nextBuckets,
            )
        } else {
            f.copy(
                proactiveNegative = f.proactiveNegative + 1,
                cooldownMultiplier = (f.cooldownMultiplier * 1.35).coerceIn(0.65, 3.0),
                bucketReceptivity = nextBuckets,
            )
        }
        state = state.copy(feedbackStats = next, updatedAtMs = nowMs)
    }

    @Synchronized
    fun updateQuietHours(quietHours: NightQuietHours, nowMs: Long) {
        state = state.copy(quietHours = quietHours, updatedAtMs = nowMs)
    }

    @Synchronized
    fun tickDrives(nowMs: Long, personVisible: Boolean, charging: Boolean) {
        val next = state.drives.tick(nowMs, personVisible, charging)
        if (next != state.drives) {
            state = state.copy(drives = next)
        }
    }

    @Synchronized
    fun noteUserInteraction(nowMs: Long) {
        state = state.copy(drives = state.drives.onUserInteraction(nowMs), updatedAtMs = nowMs)
    }

    @Synchronized
    fun noteActionOutcome(success: Boolean, isExploration: Boolean, nowMs: Long) {
        state = state.copy(drives = state.drives.onActionOutcome(success, isExploration, nowMs))
    }

    @Synchronized
    fun recordWorkingMemory(
        trigger: String,
        thought: String,
        actionSummary: String?,
        pendingIntent: String?,
        nowMs: Long,
    ) {
        val cleanThought = thought.trim().take(80)
        if (cleanThought.isBlank() && actionSummary.isNullOrBlank() && pendingIntent.isNullOrBlank()) return
        val item = WorkingMemoryItem(
            timestampMs = nowMs,
            trigger = trigger,
            thought = cleanThought,
            actionSummary = actionSummary?.trim()?.take(80)?.takeIf { it.isNotBlank() },
            pendingIntent = pendingIntent?.trim()?.take(80)?.takeIf { it.isNotBlank() },
        )
        state = state.copy(
            workingMemory = (state.workingMemory + item).takeLast(maxWorkingMemory),
            updatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun addReminder(delayMinutes: Int, message: String, notifyWechat: Boolean, nowMs: Long): LocalReminder? {
        val cleanMsg = message.trim().take(120)
        if (cleanMsg.isBlank()) return null
        val boundedMin = delayMinutes.coerceIn(1, 7 * 24 * 60)
        val reminder = LocalReminder(
            id = "rem_${nowMs}_${state.reminders.size + 1}",
            fireAtMs = nowMs + boundedMin * 60_000L,
            message = cleanMsg,
            notifyWechat = notifyWechat,
            createdAtMs = nowMs,
        )
        state = state.copy(
            reminders = (state.reminders + reminder).sortedBy { it.fireAtMs }.take(maxReminders),
            updatedAtMs = nowMs,
        )
        return reminder
    }

    @Synchronized
    fun popDueReminders(nowMs: Long): List<LocalReminder> {
        val due = state.reminders.filter { it.fireAtMs <= nowMs }
        if (due.isEmpty()) return emptyList()
        state = state.copy(
            reminders = state.reminders.filter { it.fireAtMs > nowMs },
            updatedAtMs = nowMs,
        )
        return due
    }

    @Synchronized
    fun activeReminders(nowMs: Long): List<LocalReminder> = state.reminders.filter { it.fireAtMs > nowMs }

    @Synchronized
    fun evolve(
        traitDeltas: Map<String, Double> = emptyMap(),
        newQuirk: String? = null,
        selfSummary: String? = null,
        userNickname: String? = null,
        nowMs: Long,
        countInteraction: Boolean = true,
    ) {
        val nextTraits = if (traitDeltas.isEmpty()) state.traits else state.traits.applyDeltas(traitDeltas)
        val nextQuirks = if (!newQuirk.isNullOrBlank()) {
            val cleaned = newQuirk.trim().take(48)
            (state.quirks.filterNot { it == cleaned } + cleaned).takeLast(maxQuirks)
        } else state.quirks
        val nextSummary = selfSummary?.trim()?.takeIf { it.isNotBlank() }?.take(160) ?: state.selfSummary
        val nextNick = userNickname?.trim()?.takeIf { it.isNotBlank() }?.take(24) ?: state.userNickname
        state = state.copy(
            traits = nextTraits,
            quirks = nextQuirks,
            selfSummary = nextSummary,
            userNickname = nextNick,
            totalInteractions = if (countInteraction) state.totalInteractions + 1 else state.totalInteractions,
            updatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun remember(
        category: MemoryCategory,
        content: String,
        importance: Int = 3,
        nowMs: Long,
    ): MemoryEntry? {
        val cleaned = content.trim().take(180)
        if (cleaned.isBlank()) return null
        val boundedImportance = importance.coerceIn(1, 5)
        val newBigrams = extractBigrams(cleaned)
        // 精确相等或中文 2-gram 相似度 ≥ 0.72 视为重复记忆，直接归并更新
        val existing = state.memories.firstOrNull { m ->
            m.category == category && (
                m.content.equals(cleaned, ignoreCase = true) ||
                    (newBigrams.size >= 3 && jaccardSimilarity(newBigrams, extractBigrams(m.content)) >= 0.72)
                )
        }
        val updatedList = if (existing != null) {
            state.memories.map {
                if (it.id == existing.id) {
                    it.copy(
                        content = if (cleaned.length >= it.content.length) cleaned else it.content,
                        importance = maxOf(it.importance, boundedImportance),
                        lastReferencedAtMs = nowMs,
                    )
                } else it
            }
        } else {
            val entry = MemoryEntry(
                id = "mem_${nowMs}_${state.memories.size + 1}",
                category = category,
                content = cleaned,
                importance = boundedImportance,
                createdAtMs = nowMs,
                lastReferencedAtMs = nowMs,
            )
            trimMemories(state.memories + entry)
        }
        state = state.copy(memories = updatedList, updatedAtMs = nowMs)
        return updatedList.lastOrNull { it.id == existing?.id || it.content == cleaned }
    }

    @Synchronized
    fun forget(memoryId: String, nowMs: Long): Boolean {
        val next = state.memories.filterNot { it.id == memoryId }
        if (next.size == state.memories.size) return false
        state = state.copy(memories = next, updatedAtMs = nowMs)
        return true
    }

    @Synchronized
    fun resetToSeed(nowMs: Long) {
        state = EvolvingPersonalityState(quietHours = state.quietHours, updatedAtMs = nowMs)
    }

    /**
     * 检索最相关 + 最重要 + 最新的记忆：
     * 结合中文 2-gram 重叠率、关键词命中与指数时间衰减，解决无空格中文长句检索失效问题。
     */
    @Synchronized
    fun recall(query: String? = null, limit: Int = 12, nowMs: Long = System.currentTimeMillis()): List<MemoryEntry> {
        if (state.memories.isEmpty()) return emptyList()
        val q = query.orEmpty().trim()
        val tokens = q
            .split(Regex("[\\s,，。！？!?、;；:：]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
        val queryBigrams = extractBigrams(q)
        return state.memories
            .sortedByDescending { entry ->
                val exactBonus = if (tokens.isEmpty()) 0.0 else {
                    tokens.count { tok -> entry.content.contains(tok, ignoreCase = true) } * 3.0
                }
                val bigramBonus = if (queryBigrams.isEmpty()) 0.0 else {
                    val entryBigrams = extractBigrams(entry.content)
                    val overlap = queryBigrams.count { it in entryBigrams }
                    (overlap.toDouble() / queryBigrams.size.coerceAtLeast(1)) * 12.0 + overlap * 1.5
                }
                val ageDays = ((nowMs - entry.lastReferencedAtMs).coerceAtLeast(0L)) / 86_400_000.0
                val recencyBonus = exp(-ageDays / 7.0) * 1.5
                entry.importance * 1.2 + exactBonus + bigramBonus + recencyBonus
            }
            .take(limit.coerceIn(1, 30))
    }

    private fun trimMemories(list: List<MemoryEntry>): List<MemoryEntry> {
        if (list.size <= maxMemories) return list
        return list.sortedWith(
            compareByDescending<MemoryEntry> { it.importance }
                .thenByDescending { it.lastReferencedAtMs },
        ).take(maxMemories).sortedBy { it.createdAtMs }
    }

    companion object {
        private val NOISE_REGEX = Regex("[\\s,，。！？!?、;；:：\"'“”‘’()（）\\[\\]【】\\-_]+")

        internal fun extractBigrams(text: String): Set<String> {
            val norm = text.lowercase().replace(NOISE_REGEX, "")
            if (norm.length < 2) return emptySet()
            val out = LinkedHashSet<String>(norm.length)
            for (i in 0 until norm.length - 1) {
                out += norm.substring(i, i + 2)
            }
            return out
        }

        internal fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val inter = a.count { it in b }
            val union = a.size + b.size - inter
            return if (union <= 0) 0.0 else inter.toDouble() / union.toDouble()
        }
    }
}
