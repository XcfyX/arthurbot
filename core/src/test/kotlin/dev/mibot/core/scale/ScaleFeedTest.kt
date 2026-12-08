package dev.mibot.core.scale

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 主 App 与体脂秤 App 之间的只读数据契约：一份序列化，两边同构。 */
class ScaleFeedTest {

    private fun record(id: String = "20261127120000-00A1", ts: String = "2026-11-27T12:00:00+08:00") =
        ScaleRecord(
            recordId = id, ts = ts, tsSynced = true, tsSource = "ntp",
            userId = "owner", source = "auto", confidence = "high",
            weightKg = 72.85, imp1 = 543.0, imp2 = 486.0, adc = listOf(543, 486),
            algType = 41, rssi = -67, firmware = "mibot9-scale-1.0.0",
        )

    @Test
    fun encodeDecodeRoundTripsRecordsAndNarration() {
        val entries = listOf(
            ScaleFeed.Entry(record(), "体重 72.85 公斤。", "model"),
            ScaleFeed.Entry(record("20261127130000-00B2", "2026-11-27T13:00:00+08:00"), null, null),
        )
        val json = ScaleFeed.encode(ScaleProfiles.DEFAULT_JSON, entries, 1_700_000_000_000L)
        val back = ScaleFeed.decode(json)
        assertNotNull(back)
        assertEquals(2, back.entries.size)
        assertEquals("2026-11-27T12:00:00+08:00", back.entries.first().record.ts)
        assertEquals(72.85, back.entries.first().record.weightKg, 1e-9)
        assertEquals("体重 72.85 公斤。", back.entries.first().narrative)
        assertEquals("model", back.entries.first().narrationSource)
        assertEquals(2, back.profiles.members.size)
    }

    @Test
    fun encodeKeepsFirmwareJsonLineIntact() {
        val json = ScaleFeed.encode(ScaleProfiles.DEFAULT_JSON, listOf(ScaleFeed.Entry(record())))
        val back = ScaleFeed.decode(json)
        assertNotNull(back)
        assertEquals(record().toJsonLine(), back.entries.single().record.toJsonLine())
    }

    @Test
    fun decodeRejectsForeignPayload() {
        assertNull(ScaleFeed.decode("""{"schema":"other/v1","records":[]}"""))
        assertNull(ScaleFeed.decode("not json"))
    }

    @Test
    fun repositoryLinesDedupeByRecordIdAndSortByTime() {
        val a = record("20261127120000-00A1", "2026-11-27T12:00:00+08:00")
        val b = record("20261127100000-00B2", "2026-11-27T10:00:00+08:00")
        val snapshot = ScaleFeed.fromRepositoryLines(
            ScaleProfiles.DEFAULT_JSON,
            sequenceOf(a.toJsonLine(), b.toJsonLine(), a.toJsonLine(), "  ", "{bad json"),
        )
        assertEquals(2, snapshot.entries.size)
        assertEquals("2026-11-27T10:00:00+08:00", snapshot.entries.first().record.ts)
        assertEquals(listOf(b.recordId, a.recordId), snapshot.entries.map { it.record.recordId })
    }

    @Test
    fun bodyFatFromMainAppIsCarriedReadOnly() {
        val entries = listOf(ScaleFeed.Entry(record(), bodyFatPercent = 16.32))
        val back = ScaleFeed.decode(ScaleFeed.encode(ScaleProfiles.DEFAULT_JSON, entries))
        assertNotNull(back)
        assertEquals(16.32, back.entries.single().bodyFatPercent!!, 1e-9)
        // 仓库兜底没有这一项，必须是 null 而不是 0，界面据此判断要不要自己算。
        val fromRepo = ScaleFeed.fromRepositoryLines(
            ScaleProfiles.DEFAULT_JSON, sequenceOf(record().toJsonLine()),
        )
        assertNull(fromRepo.entries.single().bodyFatPercent)
    }

    @Test
    fun emptyFeedStillCarriesDefaultProfiles() {
        val json = ScaleFeed.encode("", emptyList())
        val back = ScaleFeed.decode(json)
        assertNotNull(back)
        assertTrue(back.entries.isEmpty())
        assertEquals(2, back.profiles.members.size)
    }
}
