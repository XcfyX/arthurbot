package dev.mibot.runtime.scale

import dev.mibot.core.scale.CompletedEvent
import dev.mibot.core.scale.ScaleAnalysis
import dev.mibot.core.scale.ScaleRecord

/**
 * Builds the weigh-card event without changing the frozen [CompletedEvent] contract.
 *
 * The card trigger must fire after narration is stored, so [ScaleRuntime] publishes this event
 * only once `narrate`/`updateNarrative` have completed. Numbers are copied from
 * [ScaleAnalysis.Result]; none are recomputed here.
 */
internal object ScaleCompletion {
    const val FAT_IMPROVE_BAND = 0.25

    fun build(
        sequence: Long,
        record: ScaleRecord,
        analysis: ScaleAnalysis.Result,
        previousVsLastFat: Double?,
        narrationText: String,
        nowMs: Long,
    ): CompletedEvent {
        val currentFat = analysis.vsLastFat
        val previousFat = previousVsLastFat
        val consecutiveFatImprove = currentFat != null && previousFat != null &&
            currentFat < -FAT_IMPROVE_BAND && previousFat < -FAT_IMPROVE_BAND
        return CompletedEvent(
            sequence = sequence,
            recordId = record.recordId,
            completedAtMs = nowMs,
            weightKg = record.weightKg,
            bodyFatPercent = analysis.body?.bodyFatPercent,
            hasResistance = analysis.hasResistance,
            vsLastWeight = analysis.vsLastWeight,
            vsLastFat = analysis.vsLastFat,
            recordCount30 = analysis.recordCount30,
            consecutiveFatImprove = consecutiveFatImprove,
            narrationText = narrationText,
        )
    }
}
