package dev.mibot.core.scale

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

/**
 * `profiles.json`（仓库里的成员档案 + 自动归属区间）与 `identity_matcher` 的 Kotlin 版。
 *
 * 归属规则：命中唯一成员 -> 该成员 / high；命中 0 个 -> guest / low；命中多个（区间重叠）
 * -> unassigned / low。区间重叠是合法的，按仓库说明“重叠即判 unassigned”。
 */
object ScaleProfiles {
    data class Member(
        val userId: String,
        val displayName: String,
        val sex: String,
        val birthYear: Int,
        val heightCm: Int,
        val weightMin: Double?,
        val weightMax: Double?,
        val imp1Min: Double?,
        val imp1Max: Double?,
        val note: String,
    ) {
        val useWeight: Boolean get() = weightMin != null && weightMax != null
        val useImp: Boolean get() = imp1Min != null && imp1Max != null
    }

    data class ProfileSet(val members: List<Member>) {
        fun byId(userId: String): Member? = members.firstOrNull { it.userId == userId }
        fun isEmpty(): Boolean = members.isEmpty()
    }

    data class Identity(
        val userId: String,
        val source: String,
        val confidence: String,
    )

    /** 仓库读不到时的兜底档案；保证首次离线也能正常归属、写握手帧。 */
    val DEFAULT_JSON: String = """
        {
          "version": 1,
          "schema": "afu-scale-profiles/v1",
          "unit": "kg",
          "members": [
            {"user_id":"owner","display_name":"Owner","sex":"male","birth_year":1995,"height_cm":175,
             "auto_match":{"weight_min":60.0,"weight_max":75.0,"imp1_min":380,"imp1_max":620},"note":"Primary profile (example)"},
            {"user_id":"member_b","display_name":"Member B","sex":"female","birth_year":1996,"height_cm":165,
             "auto_match":{"weight_min":48.0,"weight_max":62.0,"imp1_min":420,"imp1_max":700},"note":"Secondary profile (example)"}
          ]
        }
    """.trimIndent()

    fun parse(json: String): ProfileSet? {
        return runCatching {
            val root = JSONObject(json)
            val arr = root.optJSONArray("members") ?: return@runCatching null
            val members = ArrayList<Member>(arr.length())
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("user_id", "").trim()
                if (id.isEmpty()) continue
                val am = m.optJSONObject("auto_match")
                members.add(
                    Member(
                        userId = id,
                        displayName = m.optString("display_name", id),
                        sex = m.optString("sex", "male"),
                        birthYear = m.optInt("birth_year", 0),
                        heightCm = m.optInt("height_cm", 0),
                        weightMin = am?.nullableDouble("weight_min"),
                        weightMax = am?.nullableDouble("weight_max"),
                        imp1Min = am?.nullableDouble("imp1_min"),
                        imp1Max = am?.nullableDouble("imp1_max"),
                        note = m.optString("note", ""),
                    )
                )
            }
            ProfileSet(members)
        }.getOrNull()
    }

    fun default(): ProfileSet = parse(DEFAULT_JSON) ?: ProfileSet(emptyList())

    /**
     * 命中唯一成员 -> 该成员 / high；0 个或重叠多个 -> unassigned / low。
     * 与固件 `IdentityMatcher::match` 一致；guest 只能由秤上的按键锁定身份产生，自动匹配不会给。
     */
    fun match(profiles: ProfileSet, weightKg: Double, imp1: Double?): Identity {
        if (profiles.isEmpty()) return Identity("unassigned", "auto", "low")
        val hits = profiles.members.filter { m ->
            var ok = true
            if (m.useWeight) {
                val lo = m.weightMin!!
                val hi = m.weightMax!!
                ok = weightKg in lo..hi
            }
            if (ok && m.useImp) ok = imp1 != null && imp1 in m.imp1Min!!..m.imp1Max!!
            ok
        }
        return when {
            hits.size == 1 -> Identity(hits[0].userId, "auto", "high")
            else -> Identity("unassigned", "auto", "low")
        }
    }

    /** 按测量日期算年龄，别用当前年份硬减。 */
    fun ageAt(birthYear: Int, epochMillis: Long): Int {
        if (birthYear <= 1900) return 30
        val year = Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.ofHours(8)).year
        return (year - birthYear).coerceIn(5, 120)
    }

    data class Body(val heightCm: Int, val age: Int, val sexMale: Boolean)

    /**
     * 写握手帧用的身体参数。优先取指定成员；没有就取 owner；都没有用 170/30/男 的兜底。
     * 这正是固件 `applyOwnerIdentity()` 的行为，只是把兜底值保留给离线首称。
     */
    fun bodyFor(profiles: ProfileSet, userId: String, epochMillis: Long): Body {
        val member = profiles.byId(userId) ?: profiles.byId("owner") ?: profiles.members.firstOrNull()
        if (member == null) return Body(170, 30, true)
        val height = member.heightCm.takeIf { it in 50..250 } ?: 170
        val age = ageAt(member.birthYear, epochMillis)
        return Body(height, age, BodyComposition.isMale(member.sex))
    }
}

private fun JSONObject.nullableDouble(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val v = optDouble(key, Double.NaN)
    return if (v.isFinite()) v else null
}
