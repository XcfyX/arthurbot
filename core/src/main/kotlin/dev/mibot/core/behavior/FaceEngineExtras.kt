package dev.mibot.core.behavior

import dev.mibot.core.state.FaceExpression

/**
 * Optional, host-supplied inputs for the Phase 1 face engine. Every field has a neutral default, so
 * [FaceEngine.update] with three arguments is exactly the pre-Phase-1 path.
 *
 * `card*` fields are the split-card choreographer's P3 stage; `touchPetActive` is #49; the `*AtMs`
 * timestamps are event times (0 = not happened) and the engine applies its own bounded windows.
 */
data class FaceEngineExtras(
    /** null falls back to [DefaultPhoneBatterySource]. */
    val battery: BatterySignal? = null,
    /** SplitCardChoreographer P3 stage expression (GUIDE_GLANCE / result / FAREWELL_SMILE). */
    val cardExpression: FaceExpression? = null,
    /** S1_ENTER_GUIDE strong guide lock, +0.40 in §1.1. */
    val cardGazeLockX: Double? = null,
    /** Negative weighing reaction's 900ms atomic lock. */
    val cardAtomicLock: Boolean = false,
    /** ScaleRuntime.Ui.weighing: no split card may appear while true. */
    val weighingInProgress: Boolean = false,
    /** #49 touch-pet gesture active. */
    val touchPetActive: Boolean = false,
    /** #37 local night window and a voice turn is in progress. */
    val isNightHours: Boolean = false,
    /** #30 ASR low-confidence event time; null/0 = none. Source still pending Muse verification. */
    val asrLowConfidenceAtMs: Long = 0L,
    /** #52 sudden ambient-light step event time; 0 = none. */
    val glareAtMs: Long = 0L,
    /** #64 photo-shutter event time; 0 = none. */
    val photoShutterAtMs: Long = 0L,
)
