package dev.mibot.core.rules

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.WorldState
import kotlin.math.PI

data class RuleMatch(val skills: List<Skill>, val reason: String)

/**
 * Deterministic natural-language front end for bounded motion requests.
 *
 * The Brain (LLM) is model-dependent and needs a live service; a user standing next to the robot still
 * needs "向前走 30 厘米" to mean exactly that. The patterns here only recognise the frozen motion
 * vocabulary (forward/backward distance, left/right rotation) and produce [Skill]s — they never produce
 * a PWM value, a speed the vocabulary cannot express, or an unbounded plan. Nothing here dispatches:
 * the result goes through the same Runtime gates ([dev.mibot.core.behavior.RobotRuntime]) as any other
 * request.
 *
 * A single clause is still matched by the original anchored patterns, so existing wording keeps its
 * exact meaning. Several clauses ("前进 30 厘米，然后右转 90 度") are tokenised instead: the whole
 * string must be motion clauses separated only by recognised connectives, otherwise this parser
 * refuses and the request falls through to the Brain. A partially understood plan is never executed.
 */
class RuleEngine {
    private val number = "([0-9]+(?:\\.[0-9]+)?|[零〇一二两三四五六七八九十百千点]+)"
    private val move = Regex("^(?:请|麻烦)?(?:往|向)?(前进|后退|退后|前走|后走|前|后)(?:走|移动)?$number(厘米|公分|米|cm|m)$", RegexOption.IGNORE_CASE)
    private val rotate = Regex("^(?:请)?(?:向|往)?(左|右)(?:转|旋转)$number(?:度|°)$")

    /**
     * One motion clause anywhere in the text. Signed semantics match the anchored patterns above:
     * a distance is absolute metres and the direction word carries the sign; a rotation is positive
     * for a left turn and negative for a right turn (the Runtime's own convention).
     */
    private val motionToken = Regex(
        "(?:请|麻烦)?(?:先)?(?:向|往)?(前进|后退|退后|前走|后走|前|后)(?:走|移动)?$number(厘米|公分|米|cm|m)" +
            "|(?:请)?(?:向|往)?(左|右)(?:转|旋转)($number)(?:度|°)",
        RegexOption.IGNORE_CASE,
    )

    /** Text allowed between two clauses: punctuation plus the connectives a person actually says. */
    private val clauseSeparator = Regex(
        "^(?:[\\s，,、；;。.!！?？]|然后|接着|随后|之后|再|并且|和|and|then)*$",
        RegexOption.IGNORE_CASE,
    )

    fun isStop(text: String): Boolean {
        val t = normalize(text)
        return Regex("\\bstop\\b").containsMatchIn(text.lowercase()) || t.contains("停止") || t.contains("别动") || t.contains("不要动") || t.contains("急停") || Regex("^(?:请|先|马上|立刻|赶紧|立即|给我)?停").containsMatchIn(t)
    }

    fun match(text: String, world: WorldState? = null): RuleMatch? {
        if (isStop(text)) return RuleMatch(listOf(Skill.Stop), "priority_stop")
        val t = normalize(text)
        if (t == "模拟探索") return RuleMatch(listOf(Skill.Explore), "explicit_mock_explore")
        if (t == "模拟后退一步") return RuleMatch(listOf(Skill.BackAway()), "explicit_mock_back_away")
        if (t.startsWith("模拟去") && t.length > 3) {
            val name = t.removePrefix("模拟去")
            val location = world?.navigation?.lastKnownTargets?.mapNotNull { it.location }?.distinct()
                ?.singleOrNull { normalize(it.name) == name && it.simulated }
            return RuleMatch(listOf(if (location == null) Skill.Speak("没有这个地点的已知模拟坐标，请先明确模拟目标。") else Skill.GoTo(location)), "known_mock_location")
        }
        if (Regex("拿|抓|递|搬|爬楼|上楼|下楼|机械臂").containsMatchIn(t)) {
            return RuleMatch(listOf(Skill.Speak("我目前没有机械臂、抓取或爬楼能力，不能完成这个动作。")), "capability_boundary")
        }
        if (Regex("电量|多少电|充电|电池").containsMatchIn(t)) return RuleMatch(listOf(Skill.ReportBattery), "observed_phone_battery")
        if (Regex("刚才|刚刚|之前做|之前干").containsMatchIn(t)) return RuleMatch(listOf(Skill.ReportRecent), "recent_runtime_memory")
        motionSequence(t)?.let { return RuleMatch(it, "si_motion_sequence") }
        move.matchEntire(t)?.let {
            val amount = parseNumber(it.groupValues[2]) ?: return null
            val distance = amount * if (it.groupValues[3].lowercase() in setOf("米", "m")) 1.0 else 0.01
            val backwards = it.groupValues[1].contains("后")
            return RuleMatch(listOf(Skill.Move(if (backwards) -distance else distance)), "si_move")
        }
        rotate.matchEntire(t)?.let {
            val amount = parseNumber(it.groupValues[2]) ?: return null
            return RuleMatch(listOf(Skill.Rotate(amount * PI / 180 * if (it.groupValues[1] == "左") 1 else -1)), "si_rotate")
        }
        return null
    }

    /**
     * Two to [MAX_SEQUENCE_ACTIONS] motion clauses separated only by recognised connectives.
     *
     * The gaps are checked, not ignored: "前进 30 厘米好开心" would otherwise execute the motion and
     * silently discard the rest of the sentence. Anything this parser is not sure about is left to the
     * Brain, which is why a single clause returns null here (the anchored patterns keep precedence).
     */
    private fun motionSequence(normalized: String): List<Skill>? {
        if (normalized.length > MAX_SEQUENCE_CHARS) return null
        val matches = motionToken.findAll(normalized).toList()
        if (matches.size < 2 || matches.size > MAX_SEQUENCE_ACTIONS) return null
        var cursor = 0
        val skills = mutableListOf<Skill>()
        for (m in matches) {
            if (!clauseSeparator.matches(normalized.substring(cursor, m.range.first))) return null
            skills += skillOf(m) ?: return null
            cursor = m.range.last + 1
        }
        if (!clauseSeparator.matches(normalized.substring(cursor))) return null
        return skills
    }

    /** One tokeniser match as a bounded [Skill]; null for an unrepresentable amount or unit. */
    private fun skillOf(m: MatchResult): Skill? {
        val forward = m.groupValues[1]
        if (forward.isNotEmpty()) {
            val amount = parseNumber(m.groupValues[2]) ?: return null
            if (!amount.isFinite() || amount <= 0) return null
            val metres = amount * if (m.groupValues[3].lowercase() in setOf("米", "m")) 1.0 else 0.01
            return Skill.Move(if (forward.contains("后")) -metres else metres)
        }
        val leftOrRight = m.groupValues[4]
        if (leftOrRight.isEmpty()) return null
        val degrees = parseNumber(m.groupValues[5]) ?: return null
        if (!degrees.isFinite() || degrees <= 0) return null
        return Skill.Rotate(degrees * PI / 180 * if (leftOrRight == "左") 1 else -1)
    }

    private fun normalize(text: String) = text.trim().lowercase().replace(Regex("[\\s。，！？!?、]"), "")

    companion object {
        /** One user sentence is a bounded request, not a script: five steps is the whole vocabulary. */
        const val MAX_SEQUENCE_ACTIONS = 5

        /** The longest text this parser will tokenise; the Runtime's own input cap is 240 chars. */
        const val MAX_SEQUENCE_CHARS = 240

        fun parseNumber(text: String): Double? {
            text.toDoubleOrNull()?.let { return it.takeIf(Double::isFinite) }
            val digit = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
            val parts = text.split('点')
            if (parts.size > 2 || parts[0].isEmpty()) return null
            // Int overflow can turn an oversized Chinese distance into a small valid motion.
            var total = 0.0; var current = 0.0
            for (c in parts[0]) {
                if (digit.containsKey(c)) current = current * 10 + digit.getValue(c)
                else {
                    val unit = when (c) { '十' -> 10; '百' -> 100; '千' -> 1000; else -> return null }
                    total += (if (current == 0.0) 1.0 else current) * unit; current = 0.0
                }
            }
            val fraction = if (parts.size == 2) {
                if (parts[1].isEmpty()) return null
                val digits = parts[1].map { digit[it] ?: return null }.joinToString("")
                "0.$digits".toDouble()
            } else 0.0
            return (total + current + fraction).takeIf(Double::isFinite)
        }
    }
}
