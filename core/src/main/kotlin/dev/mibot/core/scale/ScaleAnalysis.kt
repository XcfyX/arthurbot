package dev.mibot.core.scale

import java.time.OffsetDateTime
import kotlin.math.abs

/**
 * 称重后的历史分析：和上次比、和 7/30 天均值比、30 天趋势与每周变化、体脂与体重是否同向、
 * 异常跳变。全部只用手里的记录计算，不编造未算过的指标。
 */
object ScaleAnalysis {
    data class Result(
        val body: BodyComposition.Result?,
        val hasResistance: Boolean,
        val vsLastWeight: Double?,
        val vsLastFat: Double?,
        val vsAvg7Weight: Double?,
        val vsAvg30Weight: Double?,
        val vsAvg7Fat: Double?,
        val vsAvg30Fat: Double?,
        val weeklyWeight: Double?,
        val weeklyFat: Double?,
        val weightTrend: String,
        val fatTrend: String,
        val fatSameDirection: Boolean?,
        val anomaly: String?,
        val recordCount30: Int,
        val sentence: String,
    )

    private const val DAY_MS = 86_400_000L

    private fun epochOf(ts: String): Long =
        runCatching { OffsetDateTime.parse(ts).toInstant().toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())

    private fun signed(value: Double, unit: String, digits: Int = 1): String {
        val v = Math.round(value * Math.pow(10.0, digits.toDouble())) / Math.pow(10.0, digits.toDouble())
        return when {
            abs(v) < 1e-9 -> "持平"
            v > 0 -> "上升 $v$unit"
            else -> "下降 ${-v}$unit"
        }
    }

    private fun trendOf(weekly: Double?, neutral: Double, up: String, down: String, flat: String): String =
        when {
            weekly == null -> "数据不足"
            abs(weekly) < neutral -> flat
            weekly > 0 -> up
            else -> down
        }

    /** 简单线性回归的斜率（每毫秒），乘 7 天得到每周变化。 */
    private fun weeklySlope(points: List<Pair<Long, Double>>): Double? {
        if (points.size < 2) return null
        val t0 = points.minOf { it.first }
        val xs = points.map { ((it.first - t0) / DAY_MS.toDouble()) }
        val ys = points.map { it.second }
        val n = xs.size.toDouble()
        val mx = xs.sum() / n
        val my = ys.sum() / n
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - mx
            num += dx * (ys[i] - my)
            den += dx * dx
        }
        if (den <= 1e-9) return null
        return (num / den) * 7.0
    }

    /**
     * @param history 同一 user_id、时间早于本次的记录，按时间升序。
     */
    fun analyze(
        current: ScaleRecord,
        history: List<ScaleRecord>,
        profile: ScaleProfiles.Member?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result {
        val height = profile?.heightCm?.takeIf { it in 50..250 }
        val sex = profile?.sex
        fun bodyOf(record: ScaleRecord): BodyComposition.Result? {
            if (height == null) return null
            val age = profile?.birthYear?.let { ScaleProfiles.ageAt(it, epochOf(record.ts)) } ?: 30
            return BodyComposition.estimate(
                weightKg = record.weightKg,
                heightCm = height.toDouble(),
                age = age,
                sex = sex,
                impedances = listOf(record.imp1, record.imp2),
            )
        }

        val currentBody = bodyOf(current)
        val hasResistance = (current.imp1 ?: 0.0) in 100.0..1500.0 ||
            (current.imp2 ?: 0.0) in 100.0..1500.0

        val in7 = history.filter { epochOf(it.ts) >= nowMillis - 7 * DAY_MS }
        val in30 = history.filter { epochOf(it.ts) >= nowMillis - 30 * DAY_MS }
        val last = history.lastOrNull()

        val lastBody = last?.let(::bodyOf)
        val avg7Weight = if (in7.isNotEmpty()) in7.map { it.weightKg }.average() else null
        val avg30Weight = if (in30.isNotEmpty()) in30.map { it.weightKg }.average() else null
        val fat7 = in7.mapNotNull { bodyOf(it)?.bodyFatPercent }
        val fat30 = in30.mapNotNull { bodyOf(it)?.bodyFatPercent }
        val avg7Fat = if (fat7.isNotEmpty()) fat7.average() else null
        val avg30Fat = if (fat30.isNotEmpty()) fat30.average() else null

        val weightPoints = (in30 + current).map { epochOf(it.ts) to it.weightKg }
        val fatPoints = (in30 + current).mapNotNull { r -> bodyOf(r)?.bodyFatPercent?.let { epochOf(r.ts) to it } }
        val weeklyWeight = weeklySlope(weightPoints)
        val weeklyFat = weeklySlope(fatPoints)

        val vsLastWeight = last?.let { current.weightKg - it.weightKg }
        val vsLastFat = if (currentBody != null && lastBody != null) currentBody.bodyFatPercent - lastBody.bodyFatPercent else null
        val vsAvg7Weight = avg7Weight?.let { current.weightKg - it }
        val vsAvg30Weight = avg30Weight?.let { current.weightKg - it }
        val vsAvg7Fat = if (currentBody != null && avg7Fat != null) currentBody.bodyFatPercent - avg7Fat else null
        val vsAvg30Fat = if (currentBody != null && avg30Fat != null) currentBody.bodyFatPercent - avg30Fat else null

        val weightTrend = trendOf(weeklyWeight, 0.15, "上升", "下降", "基本持平")
        val fatTrend = trendOf(weeklyFat, 0.12, "上升", "下降", "基本持平")
        val fatSameDirection = when {
            weeklyWeight == null || weeklyFat == null -> null
            abs(weeklyWeight) < 0.15 || abs(weeklyFat) < 0.12 -> null
            (weeklyWeight > 0) == (weeklyFat > 0) -> true
            else -> false
        }

        val anomalies = ArrayList<String>(3)
        if (vsLastWeight != null && abs(vsLastWeight) >= 1.5)
            anomalies.add("比上次跳变 ${ScaleRecord.num(abs(vsLastWeight))} 公斤")
        if (vsAvg7Weight != null && abs(vsAvg7Weight) >= 2.0 && abs(vsLastWeight ?: 0.0) < 1.5)
            anomalies.add("偏离 7 天均值 ${ScaleRecord.num(abs(vsAvg7Weight))} 公斤")
        if (vsLastFat != null && abs(vsLastFat) >= 3.0)
            anomalies.add("体脂比上次跳变 ${ScaleRecord.num(abs(vsLastFat))}%")
        val anomaly = anomalies.takeIf { it.isNotEmpty() }?.joinToString("；")

        val sentence = buildSentence(
            current = current,
            body = currentBody,
            hasResistance = hasResistance,
            last = last,
            vsLastWeight = vsLastWeight,
            vsLastFat = vsLastFat,
            avg7Weight = avg7Weight,
            avg30Weight = avg30Weight,
            vsAvg7Weight = vsAvg7Weight,
            vsAvg30Weight = vsAvg30Weight,
            weeklyWeight = weeklyWeight,
            weeklyFat = weeklyFat,
            weightTrend = weightTrend,
            fatTrend = fatTrend,
            fatSameDirection = fatSameDirection,
            anomaly = anomaly,
            recordCount30 = in30.size + 1,
        )

        return Result(
            body = currentBody,
            hasResistance = hasResistance,
            vsLastWeight = vsLastWeight,
            vsLastFat = vsLastFat,
            vsAvg7Weight = vsAvg7Weight,
            vsAvg30Weight = vsAvg30Weight,
            vsAvg7Fat = vsAvg7Fat,
            vsAvg30Fat = vsAvg30Fat,
            weeklyWeight = weeklyWeight,
            weeklyFat = weeklyFat,
            weightTrend = weightTrend,
            fatTrend = fatTrend,
            fatSameDirection = fatSameDirection,
            anomaly = anomaly,
            recordCount30 = in30.size + 1,
            sentence = sentence,
        )
    }

    private fun buildSentence(
        current: ScaleRecord,
        body: BodyComposition.Result?,
        hasResistance: Boolean,
        last: ScaleRecord?,
        vsLastWeight: Double?,
        vsLastFat: Double?,
        avg7Weight: Double?,
        avg30Weight: Double?,
        vsAvg7Weight: Double?,
        vsAvg30Weight: Double?,
        weeklyWeight: Double?,
        weeklyFat: Double?,
        weightTrend: String,
        fatTrend: String,
        fatSameDirection: Boolean?,
        anomaly: String?,
        recordCount30: Int,
    ): String {
        val sb = StringBuilder(220)
        sb.append("体重 ").append(ScaleRecord.num(current.weightKg)).append(" 公斤")
        if (body != null) {
            sb.append("，体脂 ").append(ScaleRecord.num(body.bodyFatPercent)).append("%")
            if (!hasResistance) sb.append("（无有效阻抗，体脂为 BMI 粗估）")
        } else {
            sb.append("，没有档案，体脂暂时算不了")
        }
        sb.append("。")

        if (last == null || recordCount30 <= 1) {
            sb.append("这是可用的第一条记录，先积累几天，再给你趋势。")
            return sb.toString()
        }

        if (vsLastWeight != null) {
            sb.append("比上次").append(signed(vsLastWeight, " 公斤"))
            if (vsLastFat != null) sb.append("、体脂").append(signed(vsLastFat, "%"))
            sb.append("；")
        }
        if (vsAvg7Weight != null) sb.append("比 7 天均值").append(signed(vsAvg7Weight, " 公斤"))
        if (vsAvg30Weight != null) {
            if (vsAvg7Weight != null) sb.append("，")
            sb.append("比 30 天均值").append(signed(vsAvg30Weight, " 公斤"))
        }
        if (vsAvg7Weight != null || vsAvg30Weight != null) sb.append("。")

        sb.append("最近 30 天体重").append(weightTrend)
        if (weeklyWeight != null) sb.append("，每周约 ").append(ScaleRecord.num(weeklyWeight)).append(" 公斤")
        if (weeklyFat != null) sb.append("；体脂").append(fatTrend).append("，每周约 ").append(ScaleRecord.num(weeklyFat)).append("%")
        sb.append("。")

        when (fatSameDirection) {
            true -> sb.append("体脂和体重同向变化。")
            false -> sb.append("体脂和体重反向变化，注意分辨是掉脂还是掉肌肉。")
            null -> if (weeklyWeight != null && weeklyFat != null) sb.append("体脂和体重近期都比较稳。")
        }

        sb.append(if (anomaly == null) "今天没有异常跳变。" else "注意：$anomaly。")
        return sb.toString()
    }
}
