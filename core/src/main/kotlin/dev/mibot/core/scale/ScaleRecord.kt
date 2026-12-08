package dev.mibot.core.scale

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 一条测量记录，字段与 `records/YYYY-MM.jsonl` 一行一一对应。
 *
 * 序列化按固件 `recordToJsonLine()` 的字段顺序和数字写法输出（紧凑 JSON、无空格），
 * 保证 App 追加到同一个仓库时和原固件写的行同构。
 */
data class ScaleRecord(
    val recordId: String,
    val ts: String,
    val tsSynced: Boolean,
    val tsSource: String,
    val userId: String,
    val source: String,
    val confidence: String,
    val weightKg: Double,
    val imp1: Double?,
    val imp2: Double?,
    val adc: List<Int>,
    val algType: Int,
    val rssi: Int,
    val firmware: String,
) {
    val month: String get() = if (ts.length >= 7) ts.substring(0, 7) else "1970-01"
    val hasImpedance: Boolean get() = (imp1 != null && imp1 > 0.0) || (imp2 != null && imp2 > 0.0)

    /** 与固件 `recordToJsonLine(r, false)` 一致的紧凑 JSON 行。 */
    fun toJsonLine(): String = buildString(256) {
        append('{')
        field("record_id", recordId)
        append(',')
        field("ts", ts)
        append(',')
        append("\"ts_synced\":").append(if (tsSynced) "true" else "false").append(',')
        field("ts_source", tsSource)
        append(',')
        field("user_id", userId)
        append(',')
        field("source", source)
        append(',')
        field("confidence", confidence)
        append(',')
        append("\"weight_kg\":").append(num(weightKg)).append(',')
        append("\"imp_1\":").append(imp1?.let(::num) ?: "null").append(',')
        append("\"imp_2\":").append(imp2?.let(::num) ?: "null").append(',')
        append("\"adc\":[")
        adc.forEachIndexed { i, v -> if (i > 0) append(','); append(v) }
        append("],")
        append("\"alg_type\":").append(algType).append(',')
        append("\"rssi\":").append(rssi).append(',')
        field("firmware", firmware)
        append('}')
    }

    private fun StringBuilder.field(name: String, value: String) {
        append('"').append(name).append("\":\"").append(escape(value)).append('"')
    }

    companion object {
        const val FIRMWARE_TAG = "mibot9-scale-1.0.0"
        private val TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx", Locale.US)
        private val CST = ZoneOffset.ofHours(8)

        fun isoTime(epochMillis: Long): String =
            TS_FORMAT.format(Instant.ofEpochMilli(epochMillis).atZone(CST))

        fun makeId(epochMillis: Long, random16: Int): String {
            val dt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.US)
                .format(Instant.ofEpochMilli(epochMillis).atZone(CST))
            return dt + "-" + String.format(Locale.US, "%04X", random16 and 0xFFFF)
        }

        private fun escape(s: String): String {
            if (s.none { it == '"' || it == '\\' || it.code < 0x20 }) return s
            val sb = StringBuilder(s.length + 8)
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    else sb.append(ch)
                }
            }
            return sb.toString()
        }

        /** ArduinoJson 风格：整数不带小数点，其余最多两位。 */
        internal fun num(value: Double): String {
            val r = Math.round(value * 100.0) / 100.0
            if (r == Math.floor(r) && Math.abs(r) < 1e15) return r.toLong().toString()
            val text = String.format(Locale.US, "%.2f", r)
            return text.trimEnd('0').trimEnd('.')
        }

        fun fromJsonLine(line: String): ScaleRecord? {
            if (line.isBlank()) return null
            return runCatching {
                val o = JSONObject(line)
                val id = o.optString("record_id", "")
                if (id.isEmpty()) return null
                val ts = o.optString("ts", "")
                val imp1 = if (o.isNull("imp_1")) null else o.optDouble("imp_1").takeIf { it.isFinite() }
                val imp2 = if (o.isNull("imp_2")) null else o.optDouble("imp_2").takeIf { it.isFinite() }
                val adc = ArrayList<Int>()
                o.optJSONArray("adc")?.let { arr -> for (i in 0 until arr.length()) adc.add(arr.optInt(i)) }
                ScaleRecord(
                    recordId = id,
                    ts = ts,
                    tsSynced = o.optBoolean("ts_synced", false),
                    tsSource = o.optString("ts_source", "estimate"),
                    userId = o.optString("user_id", "unassigned"),
                    source = o.optString("source", "auto"),
                    confidence = o.optString("confidence", "low"),
                    weightKg = o.optDouble("weight_kg", 0.0),
                    imp1 = imp1,
                    imp2 = imp2,
                    adc = adc,
                    algType = o.optInt("alg_type", 0),
                    rssi = o.optInt("rssi", -127),
                    firmware = o.optString("firmware", ""),
                )
            }.getOrNull()
        }
    }
}
