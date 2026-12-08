package dev.mibot.core.scale

import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScaleDomainTest {

    private fun record(
        id: String = "r",
        ts: String,
        weight: Double,
        user: String = "owner",
        imp1: Double? = 535.0,
        imp2: Double? = 478.0,
    ) = ScaleRecord(
        recordId = id, ts = ts, tsSynced = true, tsSource = "ntp",
        userId = user, source = "auto", confidence = "high",
        weightKg = weight, imp1 = imp1, imp2 = imp2, adc = listOfNotNull(imp1?.toInt(), imp2?.toInt()),
        algType = 41, rssi = -60, firmware = "1.0.0",
    )

    @Test
    fun bodyCompositionMatchesGuideFormula() {
        val r = BodyComposition.estimate(72.8, 174.0, 22, "male", listOf(535.0, 478.0))
        assertNotNull(r)
        assertEquals("segal_3a_male_lt20", r.model)
        assertEquals(16.0, r.bodyFatPercent, 1e-9)
        assertEquals(11.7, r.fatMassKg, 1e-9)
        assertEquals(61.1, r.fatFreeMassKg, 1e-9)
        assertEquals(79.5, r.musclePercent, 1e-9)
        assertEquals(58.8, r.waterPercent, 1e-9)
        assertEquals(4.5, r.bonePercent, 1e-9)
    }

    @Test
    fun bodyCompositionFallsBackWithoutImpedance() {
        val r = BodyComposition.estimate(70.0, 174.0, 22, "male", listOf(null, null))
        assertNotNull(r)
        assertEquals("deurenberg_bmi_fallback", r.model)
        assertEquals(16.6, r.bodyFatPercent, 1e-9)
        assertNull(r.resistanceOhm)
    }

    @Test
    fun identityPicksUniqueMemberAndGuestAndOverlap() {
        val profiles = ScaleProfiles.default()
        assertEquals("owner", ScaleProfiles.match(profiles, 70.0, 500.0).userId)
        assertEquals("member_b", ScaleProfiles.match(profiles, 78.0, 500.0).userId)
        // 73.5kg / 500Ω 同时落在两个人区间：重叠即 unassigned。
        assertEquals("unassigned", ScaleProfiles.match(profiles, 73.5, 500.0).userId)
        // 固件语义：区间外和区间重叠都判 unassigned，guest 只来自秤上按键锁。
        assertEquals("unassigned", ScaleProfiles.match(profiles, 95.0, 500.0).userId)
        assertEquals("unassigned", ScaleProfiles.match(profiles, 70.0, 900.0).userId)
    }

    @Test
    fun handshakeBodyUsesProfileAgeAtMeasurement() {
        val profiles = ScaleProfiles.default()
        val at2026 = OffsetDateTime.parse("2026-11-26T12:00:00+08:00").toInstant().toEpochMilli()
        val owner = ScaleProfiles.bodyFor(profiles, "owner", at2026)
        assertEquals(174, owner.heightCm)
        assertEquals(22, owner.age)
        assertTrue(owner.sexMale)
        val member = ScaleProfiles.bodyFor(profiles, "member_b", at2026)
        assertEquals(163, member.heightCm)
        assertEquals(24, member.age)
        assertFalse(member.sexMale)
    }

    @Test
    fun recordLineMatchesFirmwareByteForByte() {
        val r = ScaleRecord(
            recordId = "20261126123901-4DC5",
            ts = "2026-11-26T12:38:01+08:00",
            tsSynced = true,
            tsSource = "ntp",
            userId = "owner",
            source = "auto",
            confidence = "high",
            weightKg = 72.85,
            imp1 = 543.0,
            imp2 = 486.0,
            adc = listOf(543, 486),
            algType = 41,
            rssi = -67,
            firmware = "1.0.0",
        )
        val expected = "{\"record_id\":\"20261126123901-4DC5\",\"ts\":\"2026-11-26T12:38:01+08:00\"," +
            "\"ts_synced\":true,\"ts_source\":\"ntp\",\"user_id\":\"owner\",\"source\":\"auto\"," +
            "\"confidence\":\"high\",\"weight_kg\":72.85,\"imp_1\":543,\"imp_2\":486," +
            "\"adc\":[543,486],\"alg_type\":41,\"rssi\":-67,\"firmware\":\"1.0.0\"}"
        assertEquals(expected, r.toJsonLine())
    }

    @Test
    fun recordRoundTripsFromJsonLine() {
        val line = "{\"record_id\":\"19700101000210-275F\",\"ts\":\"2026-11-26T12:35:06+08:00\"," +
            "\"ts_synced\":false,\"ts_source\":\"estimate\",\"user_id\":\"unassigned\",\"source\":\"auto\"," +
            "\"confidence\":\"low\",\"weight_kg\":72.8,\"imp_1\":535,\"imp_2\":478," +
            "\"adc\":[535,478],\"alg_type\":41,\"rssi\":-64,\"firmware\":\"1.0.0\"}"
        val r = ScaleRecord.fromJsonLine(line)
        assertNotNull(r)
        assertEquals("19700101000210-275F", r.recordId)
        assertEquals(72.8, r.weightKg, 1e-9)
        assertEquals(535.0, r.imp1!!, 1e-9)
        assertFalse(r.tsSynced)
        assertEquals(line, r.toJsonLine())
    }

    @Test
    fun recordIdAndIsoUseChinaTime() {
        val epoch = OffsetDateTime.parse("2026-11-26T12:38:01+08:00").toInstant().toEpochMilli()
        assertEquals("2026-11-26T12:38:01+08:00", ScaleRecord.isoTime(epoch))
        assertEquals("20261126123801-00AF", ScaleRecord.makeId(epoch, 0xAF))
    }

    @Test
    fun analysisComparesWithLastAndAverages() {
        val now = OffsetDateTime.parse("2026-11-26T12:00:00+08:00").toInstant().toEpochMilli()
        val current = record(ts = "2026-11-26T12:00:00+08:00", weight = 72.8)
        val history = listOf(
            record(ts = "2026-10-30T12:00:00+08:00", weight = 74.0),
            record(ts = "2026-11-20T12:00:00+08:00", weight = 73.4),
            record(ts = "2026-11-25T12:00:00+08:00", weight = 73.1),
        )
        val a = ScaleAnalysis.analyze(current, history, ScaleProfiles.default().byId("owner"), now)
        assertEquals(-0.3, a.vsLastWeight!!, 1e-9)
        assertNotNull(a.vsAvg7Weight)
        assertEquals("下降", a.weightTrend)
        assertTrue(a.weeklyWeight!! < 0.0)
        assertNull(a.anomaly)
        assertTrue(a.sentence.contains("比上次下降 0.3 公斤"), a.sentence)
        assertTrue(a.sentence.contains("体脂"), a.sentence)
    }

    @Test
    fun narrationAcceptsOnlyNumbersFromFacts() {
        val now = OffsetDateTime.parse("2026-11-26T12:00:00+08:00").toInstant().toEpochMilli()
        val current = record(ts = "2026-11-26T12:00:00+08:00", weight = 72.8)
        val history = listOf(
            record(ts = "2026-11-20T12:00:00+08:00", weight = 73.4),
            record(ts = "2026-11-25T12:00:00+08:00", weight = 73.1),
        )
        val a = ScaleAnalysis.analyze(current, history, ScaleProfiles.default().byId("owner"), now)
        val facts = ScaleNarration.facts(current, a, ScaleProfiles.default().byId("owner"), now)
        assertTrue(facts.prompt.contains("72.8"))

        val good = "今天体重 72.8 公斤，体脂 16.0%。比上次下降 0.3 公斤，最近 30 天体重在下降。按现在的节奏吃和练就行。"
        val pass = ScaleNarration.validate(good, facts.allowed)
        assertTrue(pass.ok, pass.reason)
        assertEquals(3, pass.sentences)

        // 编造的体重：必须拦住。
        val bad = good.replace("72.8", "80")
        val reject = ScaleNarration.validate(bad, facts.allowed)
        assertFalse(reject.ok)
        assertTrue(reject.reason!!.contains("80"))

        // 中文数字数量词同样算未校验。
        val chinese = "今天体重七十二公斤，比上次轻了不少，继续保持。"
        assertFalse(ScaleNarration.validate(chinese, facts.allowed).ok)

        // 句数超限也退回模板。
        assertFalse(ScaleNarration.validate("体重 72.8 公斤。体脂 16.0%。趋势下降。继续努力。就这些。", facts.allowed).ok)
    }

    @Test
    fun narrationSanitizeStripsMarkdownAndListMarks() {
        val raw = "**72.8 公斤，体脂 16.0%。**\n- 比上次下降 0.3 公斤。\n保持就行。"
        val clean = ScaleNarration.sanitize(raw)
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("\n"))
        assertTrue(clean.startsWith("72.8"))
    }

    @Test
    fun narrationSanitizeStripsOrdinalPrefixes() {
        val raw = "第一句：本次体重 72.8 公斤，体脂 16.0%。第二句：比上次下降 0.3 公斤。第三句：保持就好。"
        val clean = ScaleNarration.sanitize(raw)
        assertFalse(clean.contains("第一句"), clean)
        assertFalse(clean.contains("第二句"), clean)
        assertTrue(clean.startsWith("本次体重"), clean)
    }

    @Test
    fun analysisFlagsAnomalyAndFirstRecord() {
        val now = OffsetDateTime.parse("2026-11-26T12:00:00+08:00").toInstant().toEpochMilli()
        val current = record(ts = "2026-11-26T12:00:00+08:00", weight = 72.8)
        val jumped = ScaleAnalysis.analyze(
            current,
            listOf(record(ts = "2026-11-25T12:00:00+08:00", weight = 75.0)),
            ScaleProfiles.default().byId("owner"),
            now,
        )
        assertNotNull(jumped.anomaly)
        assertTrue(jumped.sentence.contains("注意"))

        val first = ScaleAnalysis.analyze(current, emptyList(), ScaleProfiles.default().byId("owner"), now)
        assertNull(first.vsLastWeight)
        assertTrue(first.sentence.contains("第一条记录"), first.sentence)
    }
}
