package dev.mibot.core.body

/**
 * A body that exists only in software.
 *
 * Two simulated bodies answer different questions — [MockBodyService] integrates a commanded speed over
 * time, [dev.mibot.core.motion.CountGoalBodyService] plans metres into per-wheel counts and completes on
 * encoder evidence — but the app has to hold exactly one of them behind a single reference. This
 * interface is that reference: a plain [BodyService] plus the obstacle gate the existing console wiring
 * already calls, so no caller has to know which simulated model is installed.
 *
 * It deliberately carries **no** capability that could authorise physical output. Anything that needs to
 * know "can this drive a real body" asks the body's own [isSimulated] label, which is always `true`
 * here. `COUNT_TARGET_HARDWARE_QUALIFIED` is unaffected either way.
 */
interface SimulatedBody : BodyService {
    /** Local obstacle gate: setting it cuts the current motion and refuses the next one. */
    fun setObstacle(blocked: Boolean)
}
