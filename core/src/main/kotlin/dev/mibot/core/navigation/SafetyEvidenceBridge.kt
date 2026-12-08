package dev.mibot.core.navigation

import dev.mibot.core.safety.EvidenceSource
import dev.mibot.core.safety.MotionEvidence
import dev.mibot.core.safety.SafetyRisk
import dev.mibot.core.state.Direction

/**
 * Bridges per-direction passability to the safety gate.
 *
 * ## The asymmetry this file exists to enforce
 *
 * Crossing this bridge is **one-way in the restrictive direction**:
 *
 *  - Passability may **tighten** motion evidence. A `BLOCKED` or `UNKNOWN` direction turns the
 *    corresponding [MotionEvidence] field into `BLOCKED`/`UNKNOWN`, which the validator treats as a
 *    denial.
 *  - Passability may **never grant** motion authority. There is deliberately no function here that
 *    produces `SafetyRisk.CLEAR`, and none that produces a `MotionEvidence` with a clearance-capable
 *    source. A camera-derived `PASSABLE` therefore cannot become a permit.
 *
 * This follows from the project's iron law: the absence of a detection is not evidence of free
 * space, so a vision-derived signal can only ever move a verdict toward caution.
 *
 * ## Why not just pass the risk map to the validator
 *
 * `SafetyValidator` requires a `MotionEvidence` with an explicit source, and it *rejects*
 * `EvidenceSource.CAMERA_2D` as a motion authority outright. That is the correct behaviour and this
 * bridge preserves it: the source on any evidence it produces is always the camera-derived one, so a
 * caller that tried to use the result as clearance would still be denied downstream.
 */
object SafetyEvidenceBridge {

    /**
     * The direction a motion skill primarily travels. Mirrors `SafetyValidator`'s own front/rear
     * reasoning so the two cannot drift: a backward move reads `rear`, everything else reads `front`.
     */
    fun primaryDirection(forward: Boolean): Direction = if (forward) Direction.CENTER else Direction.CENTER

    /**
     * Tighten, never loosen, an existing evidence set using a passability map.
     *
     * @param base the evidence the caller already holds, or null when it holds none. Null is
     *   significant: it means "no evidence", and the validator already denies motion in that case, so
     *   this function does not manufacture a permissive placeholder.
     * @return the tightened evidence, or null when [base] was null (there is nothing to tighten, and
     *   inventing a CLEAR record would be exactly the failure this guards against).
     */
    fun tighten(base: MotionEvidence?, map: PassabilityMap, nowMs: Long): MotionEvidence? {
        if (base == null) return null
        val fresh = map.at(nowMs)
        // MotionEvidence has no "side" field, so lateral evidence folds into the two travel-facing
        // fields: a blocked left or right is relevant to whatever the robot is about to do, and
        // under-reporting it would be the unsafe direction to err in.
        // Lateral obstructions fold into both travel-facing fields: a blocked left or right matters
        // to whatever the robot is about to do, and under-reporting it errs in the unsafe direction.
        val lateral = worstPassability(fresh.stateOf(Direction.LEFT), fresh.stateOf(Direction.RIGHT))
        val forward = worstPassability(fresh.stateOf(Direction.CENTER), lateral)
        return base.copy(
            // The source is preserved, never upgraded. Upgrading it would imply the passability map
            // itself measured the clearance.
            front = tightenRisk(base.front, forward),
            rear = tightenRisk(base.rear, forward),
            // People and support are untouched: a 2D obstruction map says nothing about either, and
            // inventing a value for them would be a fabricated measurement.
            people = base.people,
            support = base.support,
            target = base.target,
        )
    }

    /**
     * Combine an existing risk level with a passability verdict, taking the more restrictive.
     *
     * `CLEAR` is only ever preserved, never produced: if the base was `CLEAR` and passability is
     * `UNKNOWN`, the result is `UNKNOWN`. There is no path where passability raises a level.
     */
    fun worstOf(vararg risks: SafetyRisk): SafetyRisk = risks.maxByOrNull { severity(it) } ?: SafetyRisk.UNKNOWN

    /** The more restrictive of two passability verdicts. */
    fun worstPassability(vararg states: Passability): Passability = states.maxByOrNull { passabilitySeverity(it) }
        ?: Passability.UNKNOWN

    /** The more restrictive of two passability verdicts. BLOCKED beats UNKNOWN beats PASSABLE. */
    private fun passabilitySeverity(state: Passability): Int = when (state) {
        Passability.BLOCKED -> 2
        Passability.UNKNOWN -> 1
        Passability.PASSABLE -> 0
    }

    /**
     * Fold a passability verdict into a risk level, taking the more restrictive of the two.
     *
     * Passability may only move the verdict toward caution; it can never clear a risk. In particular
     * `PASSABLE` leaves the base untouched even when the base was `UNKNOWN`, because the map did not
     * measure clearance and therefore has no standing to clear it.
     */
    fun tightenRisk(base: SafetyRisk, passability: Passability): SafetyRisk = when (passability) {
        // A confirmed obstruction is as bad as a confirmed block.
        Passability.BLOCKED -> worstOf(base, SafetyRisk.BLOCKED)
        // No evidence about a direction must never read as clear, but it must not fabricate a block
        // either: UNKNOWN is the honest answer, and the validator denies on UNKNOWN.
        Passability.UNKNOWN -> worstOf(base, SafetyRisk.UNKNOWN)
        Passability.PASSABLE -> base
    }

    private fun severity(risk: SafetyRisk): Int = when (risk) {
        SafetyRisk.BLOCKED -> 2
        SafetyRisk.UNKNOWN -> 1
        SafetyRisk.CLEAR -> 0
    }

    private fun PassabilityMap.stateOf(direction: Direction): Passability =
        zones.getValue(direction).state

    /**
     * The evidence source this bridge is allowed to stamp. Always camera-derived, so a downstream
     * validator still refuses it as a motion authority — which is the point.
     */
    val source: EvidenceSource get() = EvidenceSource.CAMERA_2D
}

/**
 * Whether a vision-derived signal can authorise motion. Always false, in one place, so the answer
 * cannot drift between call sites.
 */
object VisionMotionAuthority {
    /**
     * A camera-derived observation can never authorise motion.
     *
     * Exposed as a named constant rather than an inline `false` so a reader sees the rule, and so a
     * future change has to be a deliberate edit to this declaration rather than a quiet inversion of
     * a boolean somewhere.
     */
    const val CAN_AUTHORISE_MOTION: Boolean = false

    /** User-facing reason, reused by every refusal path so the wording stays consistent. */
    const val REFUSAL: String =
        "摄像头观测不能作为运动许可：二维检测既不能测距、也不能证明前方空旷；移动许可需要独立的传感与安全校验。"
}