package dev.mibot.core.ble

/**
 * What a transport does after the ESP answers a control frame with `RETIRED_SESSION`.
 *
 * The ESP retires a transport's session id when the motion lease goes idle (STOP, RELEASE, a
 * disconnect, or 1.5 s without a heartbeat) and stores it per transport. A later `TAKEOVER` or
 * `HELLO` that still carries that id is refused by name, and the ESP hands out a fresh nonce on
 * `SESSION`. The renewed id is the only one it will accept, so the request that met the refusal
 * has to be **sent again** with it.
 *
 * Renewing and dropping the request — which is what the BLE link did until this policy existed —
 * spends the operator's gesture on a frame the controller could not honour. After every STOP the
 * first press therefore vanished: the ESP was busy retiring the idle session while the pad
 * believed it had already asked. The firmware's refusal is not a verdict about the press; only the
 * replay can produce one.
 *
 * This is deliberately transport-level only. It never grants motion, never arms and never touches
 * the safety epoch: a replayed `TAKEOVER` still has to win the ESP's own arbitration, and ARM,
 * DRIVE, the lease and STOP are unchanged.
 *
 * The replay is strictly bounded:
 *  - at most once per frame, so a controller that keeps refusing cannot be hammered;
 *  - never once a STOP is queued, because that STOP outranks any hand-over;
 *  - never after the link dropped, because the renewed nonce belonged to the old GATT.
 */
object RetiredSessionRecovery {
    /** Verbs whose `RETIRED_SESSION` means "stale nonce", not "this press is refused". */
    val RENEWABLE_VERBS: Set<String> = setOf("HELLO", "TAKEOVER", "CLEARSTOP")

    /** One wire attempt: the transport's own record of what it sent and heard. */
    data class Attempt<T>(val value: T, val retiredSession: Boolean)

    /** Whether the refused verb may be replayed once after the nonce was renewed. */
    fun resendAfterRenewal(verb: String, stopQueued: Boolean, connected: Boolean): Boolean =
        verb in RENEWABLE_VERBS && !stopQueued && connected

    /**
     * Send [send] once; on `RETIRED_SESSION` renew the nonce and, for a renewable verb whose
     * preconditions still hold, replay the request exactly once. A reply on the replay is final,
     * whatever it says.
     *
     * @param send receives the attempt index (0 = the original frame, 1 = the replay) so the
     *   transport can trace the replay and rebuild the frame against the **current** session.
     * @param renew performs the `SESSION` exchange and installs the fresh nonce.
     * @param stopQueued is checked *before* the renewal (a queued STOP must be served first) and
     *   again afterwards: a STOP that arrived during it wins.
     * @param connected is read before and after the renewal; a dropped GATT cannot carry the replay
     *   and is not worth renewing.
     * @param stopLatched firmware e-stop latch; checked with the same order as a queued STOP.
     */
    suspend fun <T> run(
        verb: String,
        send: suspend (attempt: Int) -> Attempt<T>,
        renew: suspend () -> Unit,
        stopQueued: () -> Boolean,
        connected: () -> Boolean,
        /** Firmware e-stop latch: a press renewal must not be spent while the controller is latched. */
        stopLatched: () -> Boolean = { false },
    ): T {
        var attempt = 0
        while (true) {
            val result = send(attempt)
            if (!result.retiredSession) return result.value
            // A STOP/ESTOP that is already queued outranks any nonce renewal. Checking it *before*
            // renewing matters: a renewal is another ATT round trip and must not extend the time a
            // safety frame waits behind this recovery. A dropped link and a latched e-stop are
            // checked for the same reason.
            if (stopQueued() || stopLatched() || !connected()) return result.value
            renew()
            if (attempt > 0 || !resendAfterRenewal(verb, stopQueued() || stopLatched(), connected())) return result.value
            attempt++
        }
    }
}
