package dev.mibot.core.vision

import dev.mibot.core.state.Direction

/**
 * Deterministic answering of environment questions from visual facts.
 *
 * Why not just let the language model answer: a 1.7B quantised model asked "前方有什么" with a
 * JSON blob of boxes will confidently invent a room. This class produces a *grounded* answer from
 * the facts themselves, and the model's role is reduced to phrasing. Every branch here is
 * deliberately conservative:
 *
 *  - No observation → "unknown", never "nothing there".
 *  - Observed but nothing detected → says so *and* says it does not prove emptiness.
 *  - A detected object → reports class, direction and confidence, and says detection may be wrong.
 *  - Never produces a distance, a clearance, or a safety verdict.
 */

/** A question about the current environment, or an unrecognised one. */
sealed interface EnvironmentQuestion {
    data object WhatIsInFront : EnvironmentQuestion
    data class WhereIs(val thing: String) : EnvironmentQuestion
    data object IsAnyoneThere : EnvironmentQuestion
    data class HowMany(val thing: String) : EnvironmentQuestion
    data object IsItSafeToMove : EnvironmentQuestion
    data class Other(val raw: String) : EnvironmentQuestion
}

/**
 * A grounded answer. [grounded] is false when the answer is a capability/uncertainty statement
 * rather than an observation report; callers must not present an ungrounded answer as a finding.
 */
data class GroundedAnswer(
    val text: String,
    val grounded: Boolean,
    val usedFacts: VisualSceneFacts?,
    val confidence: Double,
    val refusalReason: String? = null,
)

object EnvironmentAnswerer {

    /** Loose Chinese/English question classification. Intentionally simple and predictable. */
    fun classify(input: String): EnvironmentQuestion {
        val t = input.trim().lowercase()
        fun has(vararg words: String) = words.any { t.contains(it) }
        if (has("安全", "能不能走", "可以走", "能过去", "撞")) return EnvironmentQuestion.IsItSafeToMove
        if (has("几个人", "多少人", "有几个人")) return EnvironmentQuestion.HowMany("person")
        if (has("有人", "有没有人", "谁在", "人在哪", "找到我")) return EnvironmentQuestion.IsAnyoneThere
        if (has("前面", "前方", "前面有", "前面是")) return EnvironmentQuestion.WhatIsInFront
        if (has("在哪", "在哪里", "找")) {
            val thing = t.substringAfter("找").substringBefore("在").trim()
            return EnvironmentQuestion.WhereIs(thing.ifEmpty { t.substringBefore("在哪").trim() })
        }
        if (has("看到什么", "有什么", "有什么东西", "看见了什么")) return EnvironmentQuestion.WhatIsInFront
        return EnvironmentQuestion.Other(input)
    }

    /**
     * Answer a question strictly from facts.
     *
     * @param nowMs monotonic now; facts are re-checked for freshness here rather than trusting the
     *   caller to have done it.
     */
    fun answer(question: EnvironmentQuestion, facts: VisualSceneFacts?, nowMs: Long): GroundedAnswer {
        if (facts == null) {
            return GroundedAnswer("我目前没有接入视觉输入，无法回答关于环境的问题。", false, null, 0.0, "NO_PERCEPTION")
        }
        val current = facts.at(nowMs)
        val freshness = facts.freshness(nowMs)
        if (freshness != FactFreshness.FRESH) {
            val reason = when (freshness) {
                FactFreshness.NEVER_OBSERVED -> "我还没有取得任何画面，无法回答；未知就是未知。"
                else -> "我最近一次观察已经过期（约 ${facts.observedAtMs?.let { (nowMs - it) / 1000 } ?: 0} 秒前），" +
                    "不能用旧画面描述现在；未知就是未知。"
            }
            return GroundedAnswer(reason, false, null, 0.0,
                if (freshness == FactFreshness.NEVER_OBSERVED) "NEVER_OBSERVED" else "STALE")
        }

        return when (question) {
            EnvironmentQuestion.WhatIsInFront -> {
                // Same 0.40 floor as the named-object search. `detectedObjects` deliberately keeps
                // weak boxes so `matchObjects` can report "might be a chair"; listing them here
                // would turn a maybe into a confident find.
                val frontAll = current.detectedObjects.filter { it.direction == Direction.CENTER }
                val front = frontAll.filter { it.confidence >= VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE }
                if (front.isEmpty()) {
                    val weakNote = if (frontAll.size > front.size)
                        "另有 ${frontAll.size - front.size} 个疑似目标置信度过低，未作为结果。" else ""
                    GroundedAnswer("我刚才看了一眼正前方，没有识别到达到置信度门槛的物体。$weakNote" +
                        "这不表示前方是空的或安全的，只是我没有检测到。", true, current, 0.4)
                } else {
                    val listing = front.joinToString("、") {
                        "${it.className}（置信度约 ${(it.confidence * 100).toInt()}%）"
                    }
                    GroundedAnswer("正前方识别到：$listing。检测结果可能有误；这是二维画面判断，我没有可靠的距离信息。",
                        true, current, front.maxOf { it.confidence })
                }
            }
            EnvironmentQuestion.IsAnyoneThere -> {
                // `buildVisualFacts` filters people, but a directional observation rebuilds
                // `personFacts` from the unfiltered `detectedObjects`, so enforce the floor here.
                val allPeople = current.personFacts
                val people = allPeople.filter { it.confidence >= VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE }
                val answer = if (people.isEmpty()) {
                    val weakNote = if (allPeople.size > people.size)
                        "另有 ${allPeople.size - people.size} 个疑似人物置信度过低，未作为结果。" else ""
                    GroundedAnswer("最近一帧没有识别到达到置信度的人物。$weakNote" +
                        "这不代表没有人，只是我没有检测到；未知就是未知。", true, current, 0.4)
                } else {
                    val where = people.joinToString("、") { it.direction.name.lowercase() }
                    val trend = current.motion.filter { it.className == "person" && (it.relativeApproach ?: 0.0) > 0.05 }
                    val trendText = if (trend.isNotEmpty()) "；其中有人物在画面中逐渐变大，可能正在靠近（图像趋势，不是距离）" else ""
                    GroundedAnswer("画面中有 ${people.size} 个人，位置在：$where$trendText。",
                        true, current, people.maxOf { it.confidence })
                }
                answer
            }
            is EnvironmentQuestion.WhereIs -> {
                if (question.thing.isBlank()) {
                    GroundedAnswer("你想找什么？请告诉我目标名称。", false, current, 0.0, "NO_TARGET")
                } else {
                    // Use the reason-carrying match, not a bare list. "I cannot detect that class"
                    // and "I looked and it is not here" are different statements, and reporting the
                    // first as the second would be a false claim of absence.
                    when (val match = current.matchObjects(question.thing)) {
                        else -> when (match.status) {
                            ObjectMatchStatus.UNSUPPORTED_CLASS -> GroundedAnswer(
                                "我无法通过摄像头找到「${question.thing}」：" +
                                    "它不在当前检测模型的类别表内。这不是「没有」，而是「看不到」。",
                                false, current, 0.0, "UNSUPPORTED_CLASS")
                            ObjectMatchStatus.UNUSABLE_QUERY -> GroundedAnswer(
                                "请告诉我一个具体的物体名称，例如椅子、瓶子、人。",
                                false, current, 0.0, "NO_TARGET")
                            ObjectMatchStatus.NOT_IN_FRAME -> {
                                val weakNote = if (match.weakDetections > 0)
                                    "另有 ${match.weakDetections} 个疑似目标但置信度过低，未作为结果。" else ""
                                GroundedAnswer("最近一帧没有找到「${question.thing}」。" +
                                    "这一类物体是可以识别的，但当前画面里没有达到置信度的目标。$weakNote" +
                                    "这不表示它不存在，可能只是不在视野里。", true, current, 0.3)
                            }
                            ObjectMatchStatus.FOUND -> {
                                val where = match.objects.joinToString("、") {
                                    "${it.className}（画面${it.direction.screenName()}，置信度约 ${(it.confidence * 100).toInt()}%）"
                                }
                                val weakNote = if (match.weakDetections > 0)
                                    "；另有 ${match.weakDetections} 个疑似目标置信度过低未计入" else ""
                                GroundedAnswer("找到了：$where。方向是画面中的左右位置，" +
                                    "不是实际方位角或距离$weakNote。", true, current,
                                    match.objects.maxOf { it.confidence })
                            }
                        }
                    }
                }
            }
            is EnvironmentQuestion.HowMany -> {
                val match = if (question.thing == "person") {
                    val allPeople = current.personFacts
                    val people = allPeople.filter { it.confidence >= VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE }
                    ObjectMatch("person", setOf("person"), people, allPeople.size - people.size,
                        if (people.isEmpty()) ObjectMatchStatus.NOT_IN_FRAME else ObjectMatchStatus.FOUND)
                } else current.matchObjects(question.thing)
                when (match.status) {
                    ObjectMatchStatus.UNSUPPORTED_CLASS -> GroundedAnswer(
                        "我无法统计「${question.thing}」的数量：它不在当前检测模型的类别表内。",
                        false, current, 0.0, "UNSUPPORTED_CLASS")
                    ObjectMatchStatus.UNUSABLE_QUERY -> GroundedAnswer(
                        "请告诉我一个具体的物体名称。", false, current, 0.0, "NO_TARGET")
                    else -> if (question.thing == "person" && match.objects.isEmpty()) {
                        val weakNote = if (match.weakDetections > 0)
                            "另有 ${match.weakDetections} 个疑似人物置信度过低，未计入。" else ""
                        GroundedAnswer("最近一帧没有识别到达到置信度的人物。$weakNote" +
                            "这不代表画面里没有人，只是当前没有达到置信门槛的检测。", true, current, 0.3)
                    } else {
                        GroundedAnswer(
                            "最近一帧识别到 ${match.objects.size} 个「${question.thing}」。检测可能漏检或误检，" +
                                "这个数字只是当前画面的结果。", true, current,
                            if (match.objects.isEmpty()) 0.3 else 0.6)
                    }
                }
            }
            EnvironmentQuestion.IsItSafeToMove -> GroundedAnswer(
                "我不能用摄像头画面判断是否可以安全移动。二维检测既不能测距，也不能证明前方空旷；" +
                    "移动许可需要独立的传感与安全校验，我不会根据画面给出放行结论。",
                false, current, 0.0, "NOT_A_SAFETY_AUTHORITY")
            is EnvironmentQuestion.Other -> {
                if (current.detectedObjects.isEmpty()) {
                    GroundedAnswer("最近一帧没有识别到支持类别的物体。我不知道更多信息；未知就是未知。",
                        true, current, 0.3)
                } else {
                    GroundedAnswer("最近一帧的画面：${current.sceneSummary}", true, current,
                        current.detectedObjects.maxOf { it.confidence })
                }
            }
        }
    }
}
