package dev.mibot.core.skills

/**
 * The safety context a caller injects at the execution entry, never one the executor derives.
 *
 * The executor used to fill all three itself — `epoch`/`requestEpoch` both from
 * `world.safety.motionEpoch` and `deadlineMs` from `now + 15_000` — and then validated that context,
 * which made `EPOCH_CHANGED` and `DEADLINE_EXPIRED` unreachable by construction (audit B3-05).
 *
 * - [epoch] is the caller's live epoch at the moment of the check;
 * - [requestEpoch] is the epoch this execution reserved for itself;
 * - [deadlineMs] is the absolute bound the caller set when it entered, and it must not move while the
 *   execution runs: a deadline recomputed at each check can never expire.
 */
data class SkillGuardContext(val epoch: Long, val requestEpoch: Long, val deadlineMs: Long)

/**
 * Supplies the caller's guard context on every check of one execution.
 *
 * It is a provider rather than a one-shot snapshot because the same execution is checked more than
 * once — before dispatch, before every motion primitive, and again after the caller's own guard ran —
 * and each check must see the caller's epoch as it is at that moment. Returning null means the caller
 * holds no live context for this execution (a STOP or a newer input superseded it, or it never had a
 * Runtime turn at all), and the executor then refuses the motion: no context, no motion.
 */
fun interface SkillGuard {
    fun context(): SkillGuardContext?
}
