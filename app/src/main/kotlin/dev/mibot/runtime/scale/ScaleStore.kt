package dev.mibot.runtime.scale

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mibot.core.scale.ScaleRecord
import java.time.OffsetDateTime

/**
 * 本地历史库。一条记录一行，`json` 就是将来要追加到 GitHub 的那一行原文，
 * 这样本地、仓库两边的数据在字节层面是同一份。
 */
class ScaleStore(context: Context) {

    data class Entry(
        val record: ScaleRecord,
        val narrative: String?,
        val narrationSource: String?,
        val uploaded: Boolean,
        val attempts: Int,
    )

    private val helper = object : SQLiteOpenHelper(context.applicationContext, "mibot-scale.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE records(
                    record_id TEXT PRIMARY KEY,
                    ts TEXT NOT NULL,
                    user_id TEXT NOT NULL,
                    month TEXT NOT NULL,
                    json TEXT NOT NULL,
                    narrative TEXT,
                    narration_source TEXT,
                    uploaded INTEGER NOT NULL DEFAULT 0,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_at INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            db.execSQL("CREATE INDEX idx_records_user_ts ON records(user_id, ts)")
            db.execSQL("CREATE TABLE kv(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    fun kv(key: String): String? = helper.readableDatabase
        .rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun putKv(key: String, value: String) {
        val values = ContentValues().apply { put("k", key); put("v", value) }
        helper.writableDatabase.insertWithOnConflict("kv", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** 读取最近几条称重记录生成简明体重趋势摘要，供阿瑟私下关心主人（不泄露给非主人声纹）。 */
    fun recentWeightTrendSummary(limit: Int = 5): String? = runCatching {
        val rows = mutableListOf<Pair<String, Double>>()
        helper.readableDatabase.rawQuery(
            "SELECT ts, json FROM records ORDER BY ts DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 14).toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val ts = c.getString(0).take(10)
                val obj = org.json.JSONObject(c.getString(1))
                val w = obj.optDouble("weightKg", obj.optDouble("weight_kg", Double.NaN))
                if (w.isFinite() && w > 20.0) rows += ts to w
            }
        }
        if (rows.isEmpty()) return@runCatching null
        val latest = rows.first()
        val delta = if (rows.size >= 2) latest.second - rows.last().second else null
        buildString {
            append("最近称重(${latest.first})：%.1fkg".format(latest.second))
            if (delta != null) {
                val sign = if (delta >= 0) "+" else ""
                append("，近${rows.size}次变化 ${sign}%.1fkg".format(delta))
            }
        }
    }.getOrNull()

    fun save(record: ScaleRecord, narrative: String?, narrationSource: String?, uploaded: Boolean) {
        val values = ContentValues().apply {
            put("record_id", record.recordId)
            put("ts", record.ts)
            put("user_id", record.userId)
            put("month", record.month)
            put("json", record.toJsonLine())
            put("narrative", narrative)
            put("narration_source", narrationSource)
            put("uploaded", if (uploaded) 1 else 0)
            put("attempts", 0)
            put("next_at", 0L)
            put("updated_at", System.currentTimeMillis())
        }
        helper.writableDatabase.insertWithOnConflict("records", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * 60 秒内同一人重称：覆盖原记录，不新增一行。
     *
     * The content changed, so the record must be uploaded again. Leaving `uploaded=1` made the
     * merged weighing invisible to the outbox and the repository kept the first, stale weight.
     */
    fun replace(record: ScaleRecord) {
        val values = ContentValues().apply {
            put("json", record.toJsonLine())
            put("uploaded", 0)
            put("attempts", 0)
            put("next_at", 0L)
            put("updated_at", System.currentTimeMillis())
        }
        helper.writableDatabase.update("records", values, "record_id=?", arrayOf(record.recordId))
    }

    fun updateNarrative(recordId: String, narrative: String, source: String) {
        val values = ContentValues().apply {
            put("narrative", narrative)
            put("narration_source", source)
            put("updated_at", System.currentTimeMillis())
        }
        helper.writableDatabase.update("records", values, "record_id=?", arrayOf(recordId))
    }

    fun byId(recordId: String): Entry? = query("record_id=?", arrayOf(recordId), 1).firstOrNull()

    fun lastFor(userId: String): Entry? =
        query("user_id=?", arrayOf(userId), 1).firstOrNull()

    fun since(sinceTs: String, limit: Int = 200): List<Entry> =
        query("ts>=?", arrayOf(sinceTs), limit)

    fun all(limit: Int = 2000): List<Entry> = query(null, null, limit)

    /** 同一成员、早于本次的记录，按时间升序（分析要按时间向前排）。 */
    fun historyBefore(userId: String, ts: String, limit: Int = 400): List<ScaleRecord> =
        query("user_id=? AND ts<?", arrayOf(userId, ts), limit)
            .map { it.record }
            .sortedBy { it.ts }

    fun pending(now: Long, limit: Int = 20): List<ScaleRecord> =
        query("uploaded=0 AND next_at<=?", arrayOf(now.toString()), limit).map { it.record }

    fun pendingCount(): Int = helper.readableDatabase
        .rawQuery("SELECT COUNT(*) FROM records WHERE uploaded=0", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun count(): Int = helper.readableDatabase
        .rawQuery("SELECT COUNT(*) FROM records", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun markUploaded(recordId: String) {
        val values = ContentValues().apply {
            put("uploaded", 1); put("attempts", 0); put("next_at", 0L)
        }
        helper.writableDatabase.update("records", values, "record_id=?", arrayOf(recordId))
    }

    fun markUploadFailed(recordId: String, nextAt: Long) {
        helper.writableDatabase.execSQL(
            "UPDATE records SET attempts=attempts+1, next_at=? WHERE record_id=?",
            arrayOf<Any>(nextAt, recordId),
        )
    }

    fun resetOutbox() {
        helper.writableDatabase.execSQL("UPDATE records SET next_at=0 WHERE uploaded=0")
    }

    fun monthCount(): String {
        val month = OffsetDateTime.now().toString().substring(0, 7)
        return helper.readableDatabase
            .rawQuery("SELECT COUNT(*) FROM records WHERE month=?", arrayOf(month)).use {
                if (it.moveToFirst()) it.getInt(0).toString() else "0"
            }
    }

    private fun query(where: String?, args: Array<String>?, limit: Int): List<Entry> {
        val cursor = helper.readableDatabase.query(
            "records", arrayOf("json", "narrative", "narration_source", "uploaded", "attempts"),
            where, args, null, null, "ts DESC", limit.toString(),
        )
        return cursor.use {
            val out = ArrayList<Entry>(it.count)
            while (it.moveToNext()) {
                val record = ScaleRecord.fromJsonLine(it.getString(0)) ?: continue
                out.add(
                    Entry(
                        record = record,
                        narrative = if (it.isNull(1)) null else it.getString(1),
                        narrationSource = if (it.isNull(2)) null else it.getString(2),
                        uploaded = it.getInt(3) == 1,
                        attempts = it.getInt(4),
                    )
                )
            }
            out
        }
    }
}
