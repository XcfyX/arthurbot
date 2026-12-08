package dev.mibot.core.motion

import dev.mibot.core.body.MockBodyService
import dev.mibot.core.body.SimulatedBody

/**
 * Builds the app's **simulated** body.
 *
 * Two implementations exist and only one is ever installed, because they answer a different question:
 *
 * - [MockBodyService] models the *chassis*: it integrates a commanded speed over time and reports a
 *   pose. Its durations are the command's, not an encoder's.
 * - [CountGoalBodyService] models the *count-goal path*: the same metres and radians are planned into
 *   per-wheel counts and completed only on verified `GOALSTATUS` evidence.
 *
 * Mixing them inside one body — falling back to the timed model whenever a count plan is refused —
 * would hide a refusal behind a different kind of evidence and make "completed" mean two things, so
 * the choice is made once, at construction, and the selected body is the only one the Runtime sees.
 *
 * Neither is physical. Both report `BodyType.MOCK` with `pose.simulated = true`, and
 * `COUNT_TARGET_HARDWARE_QUALIFIED` remains false: selecting count goals here does not authorise a
 * real body, and [CountGoalBodyService] refuses a [MotionSource.PHYSICAL] endpoint outright.
 */
object SimulatedBodyFactory {
    /**
     * @param countGoal whether the count-goal path should be the simulated body. Defaults to off, so
     *   the app's existing chassis simulation is unchanged unless an operator selects it.
     */
    fun create(countGoal: Boolean, monotonicMs: () -> Long): SimulatedBody =
        if (countGoal) {
            val identity = CountGoalIdentity(boot = SIMULATED_BOOT, session = SIMULATED_SESSION, epoch = SIMULATED_EPOCH)
            CountGoalBodyService(
                endpoint = SimulatedCountGoalEndpoint(identity, clock = monotonicMs),
                identity = identity,
                clock = monotonicMs,
            )
        } else {
            MockBodyService(monotonicMs = monotonicMs, isSimulated = true)
        }

    /**
     * Identity for the simulated body only.
     *
     * These are fixed software values, deliberately not a device session: nothing outside the
     * simulated endpoint ever sees them, and they must never be mistaken for an ESP session id.
     */
    const val SIMULATED_BOOT = 1L
    const val SIMULATED_SESSION = 1L
    const val SIMULATED_EPOCH = 1L
}
