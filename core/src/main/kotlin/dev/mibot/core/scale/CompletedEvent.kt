package dev.mibot.core.scale

/**
 * One structurally completed weighing event (§2.3). ScaleRuntime publishes it after
 * `narrator.narrate` / `store.updateNarrative`, so the card trigger never waits for `weighing` to flip
 * false (the finally block runs after speech today). [sequence] is monotonic and is the only
 * de-duplication key; the choreographer acts on its rising edge.
 *
 * The type lives in core because [dev.mibot.core.behavior.SplitCardChoreographer] consumes it and the
 * app `ScaleRuntime.Ui` only appends `val lastCompleted: CompletedEvent? = null`. Phase 2 fills the
 * fields from `ScaleAnalysis.Result`; nothing here recomputes them.
 */
data class CompletedEvent(
    val sequence: Long,
    val recordId: String,
    val completedAtMs: Long,
    val weightKg: Double,
    val bodyFatPercent: Double?,
    val hasResistance: Boolean,
    /** Positive = heavier than last, null = no baseline. */
    val vsLastWeight: Double?,
    /** Positive = higher body fat than last, null = no body-fat baseline. */
    val vsLastFat: Double?,
    val recordCount30: Int,
    /** Last two vsLastFat values were both < -0.25 (#45 upgrade). */
    val consecutiveFatImprove: Boolean,
    val narrationText: String,
) {
    init {
        require(sequence >= 0) { "sequence must be monotonic and non-negative" }
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        require(completedAtMs >= 0) { "completedAtMs must be non-negative" }
        require(weightKg.isFinite() && weightKg > 0) { "weightKg must be a positive measurement" }
        require(bodyFatPercent == null || bodyFatPercent.isFinite() && bodyFatPercent in 0.0..100.0) {
            "bodyFatPercent must be 0..100 when known"
        }
        require(vsLastWeight == null || vsLastWeight.isFinite()) { "vsLastWeight must be finite" }
        require(vsLastFat == null || vsLastFat.isFinite()) { "vsLastFat must be finite" }
        require(recordCount30 >= 0) { "recordCount30 must be non-negative" }
    }
}
