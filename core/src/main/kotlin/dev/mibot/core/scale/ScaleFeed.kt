package dev.mibot.core.scale

import org.json.JSONArray
import org.json.JSONObject

/**
 * 主 App（Mi9，后台）与体脂秤 App（另一台手机，纯展示）之间唯一的只读数据契约。
 *
 * 两边共用这一份序列化，避免各写一遍 JSON 字段名。局域网接口与 GitHub 兜底用的是同一份结构：
 * 局域网读的是本地库快照，GitHub 读的是仓库里的 `profiles.json` + `records 下的 jsonl 月文件`，
 * 都折算成 [Snapshot] 交给界面。
 */
object ScaleFeed {

    const val SCHEMA = "mibot-scale-feed/v1"

    data class Entry(
        val record: ScaleRecord,
        val narrative: String? = null,
        val narrationSource: String? = null,
        /** 主 App 按档案算好的体脂率；秤 App 只展示，不自己算。GitHub 兜底时没有这一项。 */
        val bodyFatPercent: Double? = null,
    )

    data class Snapshot(
        val generatedAt: String,
        val profilesJson: String,
        val entries: List<Entry>,
    ) {
        val profiles: ScaleProfiles.ProfileSet
            get() = ScaleProfiles.parse(profilesJson) ?: ScaleProfiles.default()
    }

    /** 按时间升序输出；`records` 里的每条都带该次播报原文。 */
    fun encode(
        profilesJson: String,
        entries: List<Entry>,
        generatedAt: Long = System.currentTimeMillis(),
    ): String {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("generated_at", ScaleRecord.isoTime(generatedAt))
        root.put("profiles", runCatching { JSONObject(profilesJson) }.getOrElse { JSONObject(ScaleProfiles.DEFAULT_JSON) })
        val records = JSONArray()
        for (entry in entries.sortedBy { it.record.ts }) {
            // 记录本体沿用固件同构的一行，再补两个展示字段，客户端一套解析。
            val item = JSONObject(entry.record.toJsonLine())
            if (entry.narrative != null) item.put("narrative", entry.narrative)
            if (entry.narrationSource != null) item.put("narration_source", entry.narrationSource)
            if (entry.bodyFatPercent != null) item.put("body_fat_percent", entry.bodyFatPercent)
            records.put(item)
        }
        root.put("records", records)
        return root.toString()
    }

    fun decode(json: String): Snapshot? = runCatching {
        val root = JSONObject(json)
        if (root.optString("schema") != SCHEMA) return@runCatching null
        val profiles = root.optJSONObject("profiles")?.toString() ?: ScaleProfiles.DEFAULT_JSON
        val array = root.optJSONArray("records") ?: JSONArray()
        val entries = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val record = ScaleRecord.fromJsonLine(item.toString()) ?: continue
            entries.add(
                Entry(
                    record = record,
                    narrative = item.optString("narrative", "").takeIf { it.isNotBlank() },
                    narrationSource = item.optString("narration_source", "").takeIf { it.isNotBlank() },
                    bodyFatPercent = if (item.isNull("body_fat_percent")) null
                        else item.optDouble("body_fat_percent").takeIf { it.isFinite() },
                )
            )
        }
        Snapshot(
            generatedAt = root.optString("generated_at", ""),
            profilesJson = profiles,
            entries = entries.sortedBy { it.record.ts },
        )
    }.getOrNull()

    /** GitHub 兜底：把 `records 下的 jsonl 月文件` 的行拼成同样的快照（没有播报原文，仓库里不存）。 */
    fun fromRepositoryLines(
        profilesJson: String,
        jsonlLines: Sequence<String>,
        generatedAt: Long = System.currentTimeMillis(),
    ): Snapshot {
        val entries = LinkedHashMap<String, Entry>()
        for (line in jsonlLines) {
            val text = line.trim()
            if (text.isEmpty()) continue
            val record = ScaleRecord.fromJsonLine(text) ?: continue
            // 同一个月文件被多次追加时可能有重复行，按 record_id 去重。
            entries[record.recordId] = Entry(record)
        }
        return Snapshot(
            generatedAt = ScaleRecord.isoTime(generatedAt),
            profilesJson = profilesJson,
            entries = entries.values.sortedBy { it.record.ts },
        )
    }
}
