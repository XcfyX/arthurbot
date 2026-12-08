package dev.mibot.core.scale

/**
 * 体成分估算，逐行移植自 `afu-scale-records/AI_AGENT_GUIDE.md` 第 5 节
 * （公式来源 `github.com/Mzdyl/ant-afu-welland-scale` 的 `bodycomp.py`：Segal 三式 + Deurenberg 兜底）。
 *
 * 秤只给体重和两路阻抗，体脂率/肌肉/水分/骨量全部在这里算。这是本地估算，不是厂商标定值。
 */
object BodyComposition {
    data class Result(
        val model: String,
        val resistanceOhm: Double?,
        val bodyFatPercent: Double,
        val fatMassKg: Double,
        val fatFreeMassKg: Double,
        val musclePercent: Double,
        val muscleMassKg: Double,
        val waterPercent: Double,
        val waterMassKg: Double,
        val proteinPercent: Double,
        val proteinMassKg: Double,
        val bonePercent: Double,
        val boneMassKg: Double,
        val skeletalMusclePercent: Double,
        val skeletalMuscleMassKg: Double,
        val subcutaneousFatPercent: Double,
        val subcutaneousFatMassKg: Double,
    )

    private fun clamp(v: Double, lo: Double, hi: Double): Double = maxOf(lo, minOf(hi, v))
    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0
    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0
    private fun pctMass(weightKg: Double, percent: Double): Double = weightKg * percent / 100.0

    fun isMale(sex: String?): Boolean =
        when (sex?.trim()?.lowercase()) {
            "male", "m", "man", "男", "1" -> true
            else -> false
        }

    /** 取第一路落在 100~1500 欧姆的阻抗；固件已归一化，直接用。 */
    private fun firstResistance(impedances: List<Double?>?): Double? {
        if (impedances == null) return null
        for (raw in impedances) {
            val r = raw ?: continue
            if (r.isFinite() && r in 100.0..1500.0) return r
        }
        return null
    }

    /** 无阻抗时的兜底：纯 BMI 经验式，误差大，只能当粗估。 */
    fun deurenbergBodyFatPercent(weightKg: Double, heightCm: Double, age: Int, sex: String?): Double {
        val bmi = weightKg / ((heightCm / 100.0) * (heightCm / 100.0))
        return (1.20 * bmi) + (0.23 * age) - (10.8 * (if (isMale(sex)) 1 else 0)) - 5.4
    }

    private data class Ffm(val ffm: Double, val model: String)

    /** Segal 三式：先按性别算 FFM，再按体脂阈值二次判定用哪条式子。 */
    private fun segalFfm(weightKg: Double, heightCm: Double, age: Int, sex: String?, resistanceOhm: Double): Ffm {
        val h2 = heightCm * heightCm
        if (isMale(sex)) {
            val ffmLow = 9.33285 + (0.00066360 * h2) - (0.02117 * resistanceOhm) +
                (0.62854 * weightKg) - (0.12380 * age)
            val bf = 100.0 * (weightKg - ffmLow) / weightKg
            if (bf < 20.0) return Ffm(ffmLow, "segal_3a_male_lt20")
            val ffmHigh = 14.52435 + (0.00088580 * h2) - (0.02999 * resistanceOhm) +
                (0.42688 * weightKg) - (0.07002 * age)
            return Ffm(ffmHigh, "segal_3b_male_ge20")
        }
        val ffmLow = 10.43485 + (0.00064602 * h2) - (0.01397 * resistanceOhm) + (0.42087 * weightKg)
        val bf = 100.0 * (weightKg - ffmLow) / weightKg
        if (bf < 30.0) return Ffm(ffmLow, "segal_3c_female_lt30")
        val ffmHigh = 9.37938 + (0.00091186 * h2) - (0.01466 * resistanceOhm) +
            (0.29990 * weightKg) - (0.07012 * age)
        return Ffm(ffmHigh, "segal_3d_female_ge30")
    }

    /** 返回该次测量的全部身体成分；缺参数返回 null。 */
    fun estimate(
        weightKg: Double,
        heightCm: Double,
        age: Int,
        sex: String?,
        impedances: List<Double?>? = null,
    ): Result? {
        if (!weightKg.isFinite() || !heightCm.isFinite()) return null
        if (weightKg <= 0.0 || heightCm <= 0.0 || age <= 0) return null

        val resistance = firstResistance(impedances)
        val bodyFat: Double
        val model: String
        if (resistance != null) {
            val segal = segalFfm(weightKg, heightCm, age, sex, resistance)
            val ffm = clamp(segal.ffm, weightKg * 0.35, weightKg * 0.97)
            bodyFat = 100.0 * (weightKg - ffm) / weightKg
            model = segal.model
        } else {
            bodyFat = deurenbergBodyFatPercent(weightKg, heightCm, age, sex)
            model = "deurenberg_bmi_fallback"
        }

        val clampedFat = clamp(bodyFat, if (isMale(sex)) 3.0 else 8.0, 60.0)
        val fatMass = pctMass(weightKg, clampedFat)
        val ffmMass = weightKg - fatMass
        val bonePercent = if (isMale(sex)) 4.5 else 4.0
        val musclePercent = clamp(100.0 - clampedFat - bonePercent, 20.0, 95.0)
        val lean = 100.0 - clampedFat
        val waterPercent = clamp(lean * 0.70, 25.0, 80.0)
        val proteinPercent = clamp(lean * 0.238, 5.0, 35.0)
        val skeletalPercent = clamp(musclePercent * 0.527, 10.0, 70.0)
        val subcutPercent = clamp(clampedFat * 0.72, 1.0, clampedFat)

        return Result(
            model = model,
            resistanceOhm = resistance?.let { round2(it) },
            bodyFatPercent = round1(clampedFat),
            fatMassKg = round1(fatMass),
            fatFreeMassKg = round1(ffmMass),
            musclePercent = round1(musclePercent),
            muscleMassKg = round1(pctMass(weightKg, musclePercent)),
            waterPercent = round1(waterPercent),
            waterMassKg = round1(pctMass(weightKg, waterPercent)),
            proteinPercent = round1(proteinPercent),
            proteinMassKg = round1(pctMass(weightKg, proteinPercent)),
            bonePercent = round1(bonePercent),
            boneMassKg = round1(pctMass(weightKg, bonePercent)),
            skeletalMusclePercent = round1(skeletalPercent),
            skeletalMuscleMassKg = round1(pctMass(weightKg, skeletalPercent)),
            subcutaneousFatPercent = round1(subcutPercent),
            subcutaneousFatMassKg = round1(pctMass(weightKg, subcutPercent)),
        )
    }
}
