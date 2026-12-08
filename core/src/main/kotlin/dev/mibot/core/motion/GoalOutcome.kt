package dev.mibot.core.motion

import dev.mibot.core.link.EspCountGoalFeedback

/**
 * The upper-layer outcome of a counts goal: in progress, done, failed or stopped.
 *
 * The firmware already exposes everything needed, but it exposes it as two *different* signals, and
 * conflating them is the classic way to report a stopped robot as still moving:
 *
 * - the **goal** signal lives in `GOALSTATUS`: `state` / `reason` / `delta` / `progress`;
 * - the **owner/lease** signal does **not**: when the 250 ms lease lapses, `Controller::halt()`
 *   clears the lease and the count mode but never cancels the goal, so the goal can still read
 *   `RUNNING` while the wheels have already been cut. Only `stopCounter` advancing tells you that.
 *
 * So "stopped" has two independent sources and both must be covered: a cancelled goal, and a stop
 * counter that moved for any reason (lease lapse, another transport preempting, an operator STOP).
 *
 * Completion deliberately does **not** live here: it is decided by
 * [EspCountGoalFeedback.completedFor], which also checks the boot/session/epoch/seq the goal was
 * authorised under. Pass its result in as [completed] rather than re-deriving it.
 */
object GoalOutcome {

    sealed interface Value {
        /** The goal is bound and moving (or settling); the caller may surface [progress]. */
        data class InProgress(val delta: List<Int>, val progress: List<Int>) : Value

        /** Finished and resting at the commanded counts. */
        data object Done : Value

        /** Terminal firmware fault; [reason] is the firmware's own reason string. */
        data class Failed(val reason: String) : Value

        /** Cut short — by an operator STOP, a lease lapse or another owner taking over. */
        data object Stopped : Value
    }

    /**
     * Classify one observed goal state.
     *
     * `armed` is deliberately **not** a parameter. The frozen contract phrases a stop as
     * "stopCounter advancing + armed:false", but requiring the second half is wrong in both
     * directions: `armed` is already false at rest after a normal completion (so it cannot
     * distinguish a stop from success), and a fresh STOP on a non-Wi-Fi owner leaves the body
     * un-blocked, so `armed` can read true again immediately after a genuine stop
     * (`firmware/.../Safety.h:151`). The monotonic stop counter is the signal that actually tracks
     * stops; treat `armed:false` as corroboration only.
     *
     * @param completed the result of [EspCountGoalFeedback.completedFor] for the *authorised* goal.
     * @param stopCounterAdvanced whether the body's monotonic stop counter has moved since the goal
     *   was issued.
     */
    fun of(
        feedback: EspCountGoalFeedback,
        completed: Boolean,
        stopCounterAdvanced: Boolean,
    ): Value {
        // Completion is checked first on purpose. A finished count goal leaves the body blocked and
        // disarmed, so `armed` is normally false right after success; treating that as a stop would
        // report every successful move as stopped.
        if (completed) return Value.Done
        if (stopCounterAdvanced) return Value.Stopped
        return when (feedback.state) {
            "CANCELLED" -> Value.Stopped
            "FAULT" -> Value.Failed(feedback.reason)
            // No `COMPLETED -> Done` branch on purpose: completion is decided by `completed` above,
            // which also binds boot/session/epoch/seq/delta. A COMPLETED state that did not verify
            // against the authorised goal is some *other* goal's completion, so it stays non-terminal
            // here rather than being re-derived from the state name alone.
            // IDLE means nothing is bound yet; RUNNING/SETTLING are ordinary progress.
            else -> Value.InProgress(feedback.delta, feedback.progress)
        }
    }
}
