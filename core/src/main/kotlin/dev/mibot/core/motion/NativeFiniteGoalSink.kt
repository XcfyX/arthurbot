package dev.mibot.core.motion

/**
 * The seam to a real ESP that executes a **finite goal** on its own.
 *
 * [dev.mibot.core.link.EspFiniteGoal] already defines the firmware's `MOVE` / `ROT` / `ARC` / `TASK`
 * grammar. This interface is only the delivery and the evidence: hand the encoded command over, get
 * back what the ESP bound it to, and later ask for the ESP's own result. It deliberately carries no
 * planner, no counts and no pose arithmetic — the firmware owns the motion, so nothing here may
 * re-derive a distance from encoder counts.
 *
 * Two rules make it safe to wait on:
 * - a returned [NativeGoalTicket] means the ESP **accepted** the command for the boot it names. An
 *   accepted goal is still not a finished one: only [NativeGoalResult.Completed] is completion.
 * - [result] must report what the ESP says for that ticket. If the ticket can no longer be correlated
 *   (another boot, or no link), it returns [NativeGoalResult.Unknown]; it must never reuse a stale
 *   success from an earlier goal or another boot.
 *
 * A physical adapter (e.g. the app's HTTP link to the ESP) belongs outside this module. Tests use a
 * fake; this class asserts nothing about a device.
 */
interface NativeFiniteGoalSink {
    /** The boot id this sink is currently bound to, when it knows one. */
    val boot: Long?

    /** Send one already-encoded finite-goal command. `null` means it was not accepted. */
    suspend fun submit(command: String): NativeGoalTicket?

    /** The ESP's current result for [ticket]. Non-blocking: no reply is [NativeGoalResult.Unknown]. */
    suspend fun result(ticket: NativeGoalTicket): NativeGoalResult

    /**
     * Explicit STOP: the one path that may ask the ESP to cut output. Never called for a soft detach.
     *
     * Not suspending, for the same reason [CountGoalEndpoint.stop] is not: STOP must work without a
     * reply, without the brain and without the waiting task.
     */
    fun stop()

    /**
     * Emergency stop: the same cut, with the emergency reason where the wire can express it.
     *
     * Defaults to [stop] because an ordinary STOP is a valid emergency cut too. A sink whose firmware
     * exposes a distinct ESTOP frame overrides this and emits it; a caller must not assume that
     * returning normally means the body has acknowledged or mechanically stopped.
     */
    fun emergencyStop() = stop()
}

/** What the ESP bound a command to: the id from the command text and the boot that accepted it. */
data class NativeGoalTicket(val id: Int, val boot: Long, val command: String)

sealed interface NativeGoalResult {
    /** Accepted and still executing. Says nothing about progress. */
    data object Running : NativeGoalResult

    /** The ESP reported the goal reached its target. The only completion. */
    data object Completed : NativeGoalResult

    /** The ESP reported a fault or refused the goal. */
    data class Failed(val detail: String) : NativeGoalResult

    /** The ESP reported the goal stopped without reaching its target. */
    data class Cancelled(val detail: String) : NativeGoalResult

    /**
     * No correlatable answer: dropped link, unknown id, or a different boot. Unknown is not success
     * and not failure — the caller must keep waiting or report a timeout, never a completion.
     */
    data class Unknown(val detail: String) : NativeGoalResult
}
