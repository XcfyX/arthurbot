package dev.mibot.runtime.scale

import dev.mibot.core.scale.ScaleAnalysis
import dev.mibot.core.scale.ScaleRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-24: `ScaleRuntime.Ui` must publish the frozen face-weigh-card event after narration, and the
 * "last two fat values improved" flag follows the contract without changing CompletedEvent.
 */
class ScaleCompletionTest {

    private fun record() = ScaleRecord(
        recordId = "20261129120000-ABCD",
        ts = "2026-11-29T12:00:00+08:00",
        tsSynced = true,
        tsSource = "ntp",
        userId = "owner",
        source = "auto",
        confidence = "exact",
        weightKg = 70.4,
        imp1 = null,
        imp2 = null,
        adc = emptyList(),
        algType = 0,
        rssi = -50,
        firmware = ScaleRecord.FIRMWARE_TAG,
    )

    private fun analysis(vsFat: Double?) = ScaleAnalysis.Result(
        body = null,
        hasResistance = false,
        vsLastWeight = -0.3,
        vsLastFat = vsFat,
        vsAvg7Weight = null,
        vsAvg30Weight = null,
        vsAvg7Fat = null,
        vsAvg30Fat = null,
        weeklyWeight = null,
        weeklyFat = null,
        weightTrend = "持平",
        fatTrend = "持平",
        fatSameDirection = null,
        anomaly = null,
        recordCount30 = 4,
        sentence = "模板句。",
    )

    @Test fun eventCarriesTheStoredAnalysisAndNarration() {
        val event = ScaleCompletion.build(
            sequence = 7,
            record = record(),
            analysis = analysis(-0.5),
            previousVsLastFat = -0.3,
            narrationText = "本次 70.4 公斤。体脂比上次下降。继续保持。",
            nowMs = 1_000L,
        )
        assertEquals(7L, event.sequence)
        assertEquals("20261129120000-ABCD", event.recordId)
        assertEquals(70.4, event.weightKg, 0.0)
        assertEquals(4, event.recordCount30)
        assertEquals(-0.3, event.vsLastWeight!!, 0.0)
        assertEquals(-0.5, event.vsLastFat!!, 0.0)
        assertEquals("本次 70.4 公斤。体脂比上次下降。继续保持。", event.narrationText)
    }

    @Test fun consecutiveImprovementRequiresBothRecentDeltas() {
        val current = ScaleCompletion.build(9, record(), analysis(-0.5), -0.3, "播报", 9L)
        assertTrue(current.consecutiveFatImprove)
        assertFalse(ScaleCompletion.build(10, record(), analysis(-0.1), -0.3, "播报", 10L).consecutiveFatImprove)
        assertFalse(ScaleCompletion.build(11, record(), analysis(-0.5), null, "播报", 11L).consecutiveFatImprove)
    }
}
