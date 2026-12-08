package dev.mibot.core.link

/**
 * What one transport snapshot says about an explicit STOP that was issued in a given link session.
 *
 * The fields describe a *captured state*, never a request that was merely sent:
 *  - [linkGeneration] is the session the snapshot belongs to. A reconnect, a transport switch or a
 *    reboot is a new generation, so every number copied from the old session becomes unusable;
 *  - [stopGeneration] is the generation in which the last explicit STOP/ESTOP was requested;
 *  - [ackGeneration] is the generation whose acknowledgement the snapshot carries;
 *  - [stopAck] is the transport's own receipt token (see [SafetyStopProof.ACK_TOKENS]);
 *  - [latched] is the firmware e-stop latch. `null` means the board did not say, which is never
 *    read as "not latched";
 *  - [fresh] is whether the sample is inside the transport's freshness window.
 *
 * A fresh `NOT_SENT` snapshot is deliberately **not** proof. It only says no STOP was ever issued
 * on this link, which is exactly the old snapshot a take-over/prepare step must not turn into
 * "the robot is standing still".
 */
data class SessionStopEvidence(
    val linkGeneration: Long = 0,
    val stopGeneration: Long = 0,
    val ackGeneration: Long = 0,
    val stopAck: String = "NOT_SENT",
    val latched: Boolean? = null,
    val stopCounter: Long? = null,
    val fresh: Boolean = false,
)

sealed interface StopProof {
    data object Proven : StopProof
    data class Unproven(val reason: String) : StopProof
}

/**
 * The one rule a take-over path may use to accept a cached STOP snapshot.
 *
 * It closes two concrete ways an old snapshot used to pass:
 *  1. `stopAck == "NOT_SENT"` / a default-initialised state was treated as "stopped";
 *  2. an acknowledgement captured before a reconnect (or before a newer STOP) was still applied
 *     to the new session, because nothing tied it to a session generation.
 */
object SafetyStopProof {
    /** Receipts that prove a non-latching STOP landed on the *current* session. */
    val ACK_TOKENS: Set<String> = setOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "ACK_ACCEPTED")

    /** A latching ESTOP also proves standstill once its latch has been explicitly cleared. */
    const val ESTOP_ACK = "ESP_ACK_ESTOP"

    fun prove(evidence: SessionStopEvidence): StopProof {
        if (evidence.linkGeneration <= 0L) return StopProof.Unproven("NO_LINK_SESSION")
        if (!evidence.fresh) return StopProof.Unproven("STALE_SNAPSHOT")
        if (evidence.stopGeneration <= 0L) return StopProof.Unproven("NO_STOP_IN_SESSION")
        if (evidence.stopGeneration != evidence.linkGeneration) {
            return StopProof.Unproven("STOP_FROM_OTHER_SESSION")
        }
        // Q71 (#549): `ackGeneration <= 0` means no acknowledgement was ever captured in this
        // session, not that some other session's ACK is being applied. The writer clears it to 0
        // precisely when a STOP was sent and its reply was not accepted, so classifying it as
        // ACK_FROM_OTHER_SESSION sent a whole Round 14 investigation after a session-generation
        // mismatch that did not exist. Report the honest reason instead.
        if (evidence.ackGeneration <= 0L) return StopProof.Unproven("STOP_UNCONFIRMED")
        if (evidence.ackGeneration != evidence.linkGeneration) {
            return StopProof.Unproven("ACK_FROM_OTHER_SESSION")
        }
        val ack = evidence.stopAck
        val receipt = ack in ACK_TOKENS || ack == ESTOP_ACK
        if (!receipt) return StopProof.Unproven("STOP_UNCONFIRMED")
        if (evidence.latched == true) return StopProof.Unproven("ESTOP_LATCHED")
        if (evidence.latched == null) return StopProof.Unproven("LATCH_UNKNOWN")
        return StopProof.Proven
    }
}

sealed interface LatchClearVerdict {
    data object Allowed : LatchClearVerdict
    data class Refused(val reason: String) : LatchClearVerdict
}

/**
 * Preconditions for the single explicit latch release (`CLEARSTOP`).
 *
 * The release is only sent when the caller's expectation matches the latch the board last reported:
 *  - the UI may still show a stale latched value after the board already cleared it, and blindly
 *    sending `CLEARSTOP` would then report a release that released nothing;
 *  - the reverse is worse: a `CLEARSTOP` issued while the board is *not* latched can race a new
 *    emergency stop, so the firmware would answer `NO_LATCH` while the operator believes the stop
 *    was lifted.
 * Unknown is refused too: an absent latch report is not "not latched".
 */
object LatchClearRules {
    const val LINK_UNAVAILABLE = "LATCH_CLEAR_LINK_UNAVAILABLE"
    const val STATE_UNKNOWN = "LATCH_STATE_UNKNOWN"
    const val STATE_MISMATCH = "LATCH_STATE_MISMATCH"

    fun check(connected: Boolean, observedLatched: Boolean?, expectedLatched: Boolean): LatchClearVerdict = when {
        !connected -> LatchClearVerdict.Refused(LINK_UNAVAILABLE)
        observedLatched == null -> LatchClearVerdict.Refused(STATE_UNKNOWN)
        observedLatched != expectedLatched ->
            LatchClearVerdict.Refused("$STATE_MISMATCH:expected=$expectedLatched observed=$observedLatched")
        else -> LatchClearVerdict.Allowed
    }
}

/**
 * Per-transport session generations for queued work and for an owed safety STOP.
 *
 * A queued item is tagged with the generation that accepted it. `lost()` retires that generation,
 * so every item still queued under it is void even if a reconnected link is usable again: a chunk
 * of an old session must never continue on the new one. If the lost session had live work, a STOP
 * becomes owed and survives the reconnect; the new session must deliver and confirm it before any
 * queued work may run. Confirmations from a generation that is no longer current are ignored, so a
 * late reply cannot clear a newer STOP.
 */
class LinkSessionFence {
    private var generation = 0L
    private var opened = false
    private var stopOwed = false
    private var stopRequestGeneration = 0L

    /** Start a new session generation. An owed STOP deliberately survives this. */
    @Synchronized fun open(): Long {
        generation += 1
        opened = true
        return generation
    }

    @Synchronized fun current(): Long = generation

    @Synchronized fun isOpen(): Boolean = opened

    /**
     * The link went away. [hadActiveWork] is true when this session had a live press, an accepted
     * goal, an upload in flight or a STOP that had not been confirmed: that is when a STOP is owed.
     */
    @Synchronized fun lost(hadActiveWork: Boolean) {
        opened = false
        if (hadActiveWork && !stopOwed) {
            stopOwed = true
            // The request that belonged to the dead session cannot be confirmed by the new one.
            stopRequestGeneration = 0
        }
    }

    /** Record an explicit STOP (also allowed while the link is down, so it is replayed later). */
    @Synchronized fun requestStop(gen: Long = generation): Boolean {
        if (gen != generation) return false
        stopOwed = true
        stopRequestGeneration = gen
        return true
    }

    /** Only a receipt from the current session, for the request made in that session, clears it. */
    @Synchronized fun confirmStop(gen: Long = generation): Boolean {
        if (gen != generation || !stopOwed || stopRequestGeneration != gen) return false
        stopOwed = false
        stopRequestGeneration = 0
        return true
    }

    @Synchronized fun owesStop(): Boolean = stopOwed

    /** May work queued under [gen] run now? Never on a retired generation and never before an owed STOP. */
    @Synchronized fun mayRun(gen: Long): Boolean = opened && gen == generation && !stopOwed
}
