package dev.mibot.core.scale

/**
 * 播报文本的“事实 → 模型 → 校验”链条里，不依赖 Android 的那部分。
 *
 * 数字全部由代码算好写成 [Facts.prompt]，模型只负责润色成口语；[validate] 再用 facts 里的
 * 数字白名单核对生成文本，任何对不上的数字都判不合格，由调用方退回固定模板句。
 */
object ScaleNarration {

    data class Facts(
        /** 喂给模型的事实清单（纯文本，一行一条）。 */
        val prompt: String,
        /** facts 里出现过的全部数字，允许模型原样引用（含四舍五入变体）。 */
        val allowed: Set<Double>,
        /** 模板句：模型不可用或校验不过时直接播这句。 */
        val template: String,
    )

    data class Verdict(val ok: Boolean, val reason: String?, val sentences: Int)

    private val NUMBER = Regex("""\d+(?:\.\d+)?""")
    private val SENTENCE_END = Regex("""[。！？!?]""")
    private val CHINESE_QUANTITY =
        Regex("""[零一二两三四五六七八九十百千]+(?:\s*)(?:公斤|千克|斤|%)""")

    private fun fmt(value: Double): String = ScaleRecord.num(value)

    private fun signedText(value: Double, unit: String): String {
        val v = Math.round(value * 10.0) / 10.0
        return when {
            Math.abs(v) < 1e-9 -> "持平"
            v > 0 -> "上升 ${fmt(v)}$unit"
            else -> "下降 ${fmt(-v)}$unit"
        }
    }

    /**
     * 把一次测量整理成模型可读的事实清单。只放算出来的数，不放任何推测。
     */
    fun facts(
        record: ScaleRecord,
        analysis: ScaleAnalysis.Result,
        member: ScaleProfiles.Member?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Facts {
        val who = when {
            member != null -> member.displayName
            record.userId == "unassigned" -> "未识别成员"
            else -> record.userId
        }
        val lines = ArrayList<String>(24)
        lines.add("成员：$who（user_id=${record.userId}，置信度=${record.confidence}）")
        lines.add("本次体重：${fmt(record.weightKg)} 公斤")
        val body = analysis.body
        if (body != null) {
            lines.add("体脂率：${fmt(body.bodyFatPercent)}%")
            lines.add("脂肪量：${fmt(body.fatMassKg)} 公斤")
            lines.add("去脂体重：${fmt(body.fatFreeMassKg)} 公斤")
            lines.add("肌肉量占体重：${fmt(body.musclePercent)}%")
            lines.add("水分占体重：${fmt(body.waterPercent)}%")
            lines.add("骨量占体重：${fmt(body.bonePercent)}%")
            if (!analysis.hasResistance) lines.add("说明：本次没有有效阻抗，体脂率是按身高体重粗估的")
        } else {
            lines.add("说明：这次没有匹配到成员档案，体脂类指标没有计算")
        }
        analysis.vsLastWeight?.let { lines.add("和上次相比，体重${signedText(it, " 公斤")}") }
        analysis.vsLastFat?.let { lines.add("和上次相比，体脂率${signedText(it, "%")}") }
        analysis.vsAvg7Weight?.let { lines.add("和最近 7 天平均体重相比：${signedText(it, " 公斤")}") }
        analysis.vsAvg30Weight?.let { lines.add("和最近 30 天平均体重相比：${signedText(it, " 公斤")}") }
        analysis.weeklyWeight?.let { lines.add("最近 30 天体重趋势：${analysis.weightTrend}，每周约 ${fmt(it)} 公斤") }
        analysis.weeklyFat?.let { lines.add("最近 30 天体脂趋势：${analysis.fatTrend}，每周约 ${fmt(it)}%") }
        analysis.fatSameDirection?.let {
            lines.add(if (it) "体重与体脂同向变化" else "体重与体脂反向变化")
        }
        lines.add("最近 30 天可用记录数：${analysis.recordCount30} 条")
        lines.add(if (analysis.anomaly == null) "异常跳变：无" else "异常跳变：${analysis.anomaly}")

        val prompt = lines.joinToString("\n")
        val allowed = allowedNumbers(prompt)
        return Facts(prompt = prompt, allowed = allowed, template = analysis.sentence)
    }

    /**
     * 白名单：facts 里出现过的数字，以及它们的 1 位/2 位小数舍入变体。
     * 模型把 72.85 说成 72.8 或 72.9 都只是舍入；说 80 就是编的。
     * 注意不做整数取整：79.5 取整成 80 会把“编造的 80”放进来。
     */
    fun allowedNumbers(factsText: String): Set<Double> {
        val out = LinkedHashSet<Double>()
        for (m in NUMBER.findAll(factsText)) {
            val v = m.value.toDoubleOrNull() ?: continue
            out.add(v)
            out.add(Math.round(v * 10.0) / 10.0)
            out.add(Math.round(v * 100.0) / 100.0)
        }
        return out
    }

    /** 去掉模型常见的 markdown/序号/引号包装，保留正文。 */
    fun sanitize(raw: String): String = raw
        .replace(Regex("""```[a-zA-Z]*"""), "")
        .replace("**", "").replace("__", "")
        .replace(Regex("""^\s*(?:[>*#\-•]+\s*|\d{1,2}[.、)]\s+)""", RegexOption.MULTILINE), "")
        // 模型爱在句首加“第一句：”“第二句：”，念出来很别扭，去掉。
        .replace(Regex("""(^|[。！？\s])第[一二三四五六七八九]句[：:]\s*"""), "$1")
        .replace(Regex("""[\r\n]+"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .replace(Regex("""^["“'‘]|["”'’]$"""), "")
        .trim()

    /**
     * 校验：2~4 句、长度合理、每个数字都能在白名单里找到、没有中文数字数量词。
     */
    fun validate(text: String, allowed: Set<Double>): Verdict {
        val clean = text.trim()
        if (clean.isEmpty()) return Verdict(false, "空文本", 0)
        if (clean.length < 12) return Verdict(false, "过短", 0)
        if (clean.length > 320) return Verdict(false, "过长", 0)
        if (CHINESE_QUANTITY.containsMatchIn(clean)) return Verdict(false, "出现未校验的中文数字数量词", 0)
        if (clean.contains("```") || clean.contains("**")) return Verdict(false, "含标记语言", 0)

        for (m in NUMBER.findAll(clean)) {
            val v = m.value.toDoubleOrNull()
            if (v == null || allowed.none { Math.abs(it - v) < 1e-9 }) {
                return Verdict(false, "数字 ${m.value} 不在事实清单里", 0)
            }
        }
        val sentences = SENTENCE_END.findAll(clean).count().let { if (it == 0) 1 else it }
        if (sentences !in 2..4) return Verdict(false, "句子数 $sentences 不在 2~4 之间", sentences)
        return Verdict(true, null, sentences)
    }

    fun systemPrompt(): String = """
        你是家用体脂秤的播报助手。根据给定的事实，用简体中文写 3 句口语化的话：
        第一句报本次体重和体脂；第二句和上次、最近 7 天或 30 天的均值对比，说清趋势方向；
        第三句给一句务实的小建议。
        规则：
        1. 数字只能原样引用事实里出现的数字，绝不新增、估算、换算单位，也不要说没给的指标；
        2. 事实里没有某项对比，就不提那一项；
        3. 必须写满 3 句，每句以句号结尾，不要写成一大句，也不要只写一句；
        4. 不用 markdown、不用列表、不用括号、不用引号、不加“好的”之类的开场；
        5. 只能输出正文，不要解释你在做什么。
    """.trimIndent()
}
