package dev.mibot.core.motion

import dev.mibot.core.ble.EspBleProtocol
import dev.mibot.core.link.EspCountGoalFeedback
import dev.mibot.core.link.EspLinkProtocol

/**
 * Drives one counts goal over an already-authorised ESP session: issue `MOVECOUNTS`, keep it alive
 * with `RENEWCOUNTS`, and read `GOALSTATUS` back for progress.
 *
 * This class builds frames and tracks authorisation; it does not perform I/O. A caller sends what
 * [next] returns and feeds the reply bytes to [onReply]. Keeping the transport outside is what makes
 * the timing rules testable without a device.
 *
 * The rules it enforces, all of which the firmware also enforces on its side:
 *
 * - **Every frame is a fresh `seq`**, including the reads. A repeated seq is answered `STALE`.
 * - **The goal is bound to the `seq` that created it.** `RENEWCOUNTS` carries that origin seq, so a
 *   renewal cannot silently retarget a different goal.
 * - **A late reply must not extend authorisation.** [onReply] only accepts a reply whose seq matches
 *   the frame currently in flight; a reply for an older frame is ignored rather than treated as a
 *   fresh lease.
 * - **Authorisation lapses on its own.** Once the last accepted lease has expired, [next] refuses to
 *   renew — the body has already halted, and resuming requires a new goal, not a heartbeat.
 * - **The whole goal has a hard cap** ([MAX_GOAL_DURATION_MS]), matching the firmware's own 30 s
 *   target timeout.
 *
 * The two reply kinds are **not** interchangeable and must be handled separately: a `RENEWCOUNTS`
 * acknowledgement is a plain ACK that only extends the lease, while only a `GOALSTATUS` reply carries
 * `state`/`progress`. Treating the ACK as feedback (or ignoring it as "not feedback") is how a
 * renewal loop either stalls at one lease or reports progress that was never read.
 */
class CountGoalDriver(
    private val session: Long,
    private val epoch: Long,
    private val boot: Long,
    private val now: () -> Long,
    /**
     * Allocate the next W1 sequence.
     *
     * The simulated/HIL transports own their own sequence space, so the default private counter is
     * right for them. A real ESP control socket does **not**: the firmware requires every frame on the
     * session — STATUS, HEARTBEAT and the count goal alike — to carry a strictly increasing `seq`. The
     * app supplies the link's own allocator so the goal is authorised under the same sequence space it
     * shares with the rest of the control channel. `null` keeps the private counter.
     */
    private val allocateSequence: (() -> Long)? = null,
    /**
     * The firmware clock used for each frame's absolute expiry.
     *
     * `now` is the *host* clock: leases and deadlines are measured with it. The firmware validates
     * the expiry token against its own `millis()` instead, so handing it `now` mixes two clock
     * domains. A provider that cannot name the firmware clock returns `null`, and the goal is
     * refused locally (`FIRMWARE_CLOCK_UNAVAILABLE`) rather than sent with a guessed deadline.
     * The default is `now`, which is correct only for an in-process firmware model that shares this
     * clock; a real transport must supply its own provider.
     */
    private val firmwareNow: () -> Long? = { now() },
) {
    enum class Phase { IDLE, RUNNING, TERMINAL }

    /** What the caller should send next. */
    sealed interface Next {
        data class Send(val frame: String, val seq: Long) : Next
        /** Nothing is due yet; call again later. */
        data object Wait : Next
        /** The goal is over, or authorisation lapsed before it finished. */
        data class Halted(val reason: String) : Next
    }

    var phase: Phase = Phase.IDLE
        private set

    /** The `seq` of the `MOVECOUNTS` that created the goal, i.e. what renewals must reference. */
    var originSeq: Long = 0
        private set

    private var seq = 0L
    private var delta: List<Int> = emptyList()
    private var leaseMs = 0L
    private var deadline = 0L
    private var startedAt = 0L
    private var lastRenewAt = 0L
    private var pendingSeq = 0L
    private var stopBaseline: Long? = null
    private var lastOutcome: GoalOutcome.Value? = null

    val outcome: GoalOutcome.Value? get() = lastOutcome

    /** Build the initial `MOVECOUNTS`. A locally invalid plan halts instead of reaching the wire. */
    fun start(plan: DistanceCounts.Plan.Move, leaseMs: Long = DEFAULT_LEASE_MS): Next {
        require(phase == Phase.IDLE) { "a goal is already bound" }
        val at = now()
        val firmwareAt = firmwareNow() ?: return halted("FIRMWARE_CLOCK_UNAVAILABLE")
        val origin = nextSequence()
        if (origin <= 0L) return Next.Halted("REJECTED_LOCALLY")
        val built = EspLinkProtocol.moveCounts(
            session, epoch, origin, plan.delta, plan.countsPerSecond, leaseMs,
            absoluteExpiry(firmwareAt, leaseMs),
        )
        if (built !is EspLinkProtocol.Build.Ok) return Next.Halted("REJECTED_LOCALLY")
        originSeq = origin
        delta = plan.delta
        this.leaseMs = leaseMs
        deadline = at + leaseMs
        startedAt = at
        lastRenewAt = at
        pendingSeq = origin
        phase = Phase.RUNNING
        return Next.Send(built.text, origin)
    }

    /** The link's next sequence when it owns the wire, otherwise this driver's private counter. */
    private fun nextSequence(): Long {
        val allocated = allocateSequence?.invoke() ?: (seq + 1)
        if (allocated <= 0L) return 0L
        seq = allocated
        return allocated
    }

    private fun halted(reason: String): Next {
        phase = Phase.TERMINAL
        return Next.Halted(reason)
    }

    /**
     * The frame's absolute expiry on the firmware clock.
     *
     * The firmware's `now` is unsigned 32-bit millis, and it compares with a signed difference, so
     * the deadline is stated in the same wrapped domain instead of leaking a 64-bit host value.
     */
    private fun absoluteExpiry(firmwareAtMs: Long, leaseMs: Long): Long =
        ((firmwareAtMs + leaseMs) and 0xffffffffL).let { if (it == 0L) 1L else it }

    /**
     * Ask for the next frame.
     *
     * A renewal is due once half the lease has elapsed — early enough that one dropped frame does not
     * cost the whole authorisation, late enough to leave room for a `GOALSTATUS` read in between.
     * Between renewals this reads status, because progress is the whole point of the goal.
     */
    fun next(): Next {
        if (phase != Phase.RUNNING) return Next.Halted("NOT_RUNNING")
        val at = now()
        if (at - startedAt >= MAX_GOAL_DURATION_MS) {
            phase = Phase.TERMINAL
            return Next.Halted("TARGET_TIMEOUT")
        }
        // Past the deadline the firmware has already cut the wheels; renewing now would assert an
        // authorisation that no longer exists.
        if (at > deadline) {
            phase = Phase.TERMINAL
            return Next.Halted("AUTHORIZATION_LAPSED")
        }
        val renewDue = at - lastRenewAt >= leaseMs / 2
        if (renewDue) {
            val firmwareAt = firmwareNow() ?: return halted("FIRMWARE_CLOCK_UNAVAILABLE")
            val renewalSeq = nextSequence()
            if (renewalSeq <= 0L) return Next.Wait
            val renewal = EspLinkProtocol.renewCounts(session, epoch, renewalSeq, originSeq, leaseMs,
                absoluteExpiry(firmwareAt, leaseMs))
            if (renewal is EspLinkProtocol.Build.Ok) {
                pendingSeq = renewalSeq
                lastRenewAt = at
                return Next.Send(renewal.text, renewalSeq)
            }
        }
        val statusSeq = nextSequence()
        if (statusSeq <= 0L) return Next.Wait
        val status = EspLinkProtocol.goalStatus(session, epoch, statusSeq)
        if (status is EspLinkProtocol.Build.Ok) {
            pendingSeq = statusSeq
            return Next.Send(status.text, statusSeq)
        }
        return Next.Wait
    }

    /**
     * Feed the reply bytes for the frame currently in flight.
     *
     * Returns the classified outcome when the reply carried goal state, or null when it was only a
     * renewal acknowledgement or a stale/duplicate frame. A null result never moves [outcome] — that
     * is the point of tracking [pendingSeq].
     *
     * A **refusal of the frame in flight** is not a dropped frame. `Safety.h` answers `MOVECOUNTS` with
     * `TARGET_UNAVAILABLE`/`HALTED`/`DISABLED` and `RENEWCOUNTS` with `TARGET_LOST`/`REVOKED`; those
     * are the body saying why the goal is not running. Discarding them as noise would let the caller
     * renew into a lapsed lease and report "stale feedback" instead of the firmware's own reason, so
     * they are classified as [GoalOutcome.Value.Failed] carrying that reason.
     */
    fun onReply(bytes: ByteArray, stopCounter: Long): GoalOutcome.Value? {
        val reply = EspBleProtocol.commandReply(bytes) ?: return null
        // A reply from a previous firmware boot describes a body that no longer exists, and a reply
        // from another session/epoch is not an answer to this goal even if its seq matches.
        if (reply.boot != boot) return null
        if (reply.session != session || reply.epoch != epoch) return null
        if (reply.sequence != pendingSeq) return null // late or duplicate: refreshes nothing
        if (!reply.ok) {
            // Only the frame in flight can be refused by name; anything else was filtered above.
            val refused = GoalOutcome.Value.Failed(reply.result)
            lastOutcome = refused
            phase = Phase.TERMINAL
            return refused
        }
        val at = now()
        when (reply.result) {
            "RENEWCOUNTS" -> {
                // A renewal ACK only buys time; it says nothing about progress or completion.
                val renewed = at + leaseMs
                if (renewed > deadline) deadline = renewed
                return null
            }
            "GOALSTATUS" -> Unit
            // MOVECOUNTS is accepted-not-completed: it must not be read as progress either.
            else -> return null
        }
        val feedback = EspCountGoalFeedback.parse(bytes) ?: return null
        val baseline = stopBaseline ?: stopCounter.also { stopBaseline = it }
        val value = GoalOutcome.of(
            feedback = feedback,
            completed = feedback.completedFor(boot, session, epoch, originSeq, delta),
            stopCounterAdvanced = stopCounter > baseline,
        )
        lastOutcome = value
        if (value !is GoalOutcome.Value.InProgress) phase = Phase.TERMINAL
        return value
    }

    /** Local cancellation. The caller must still send `STOP`; this only stops the renewal loop. */
    fun cancel() {
        phase = Phase.TERMINAL
    }

    companion object {
        /** The firmware accepts 50..250 ms; 250 is the longest lease it will honour. */
        const val DEFAULT_LEASE_MS = 250L
        /** Matches `CountGoal::maxDurationMs`. */
        const val MAX_GOAL_DURATION_MS = 30_000L
    }
}
