package dev.mibot.core.motion

import dev.mibot.core.ble.EspBleProtocol
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * The lifecycle of one count-goal motion task, as the Runtime sees it.
 *
 * The states are ordered so that the only way into [COMPLETED] is through [EXECUTING], and the only
 * way into [EXECUTING] is a `GOALSTATUS` receipt that carried progress. A `MOVECOUNTS` or
 * `RENEWCOUNTS` acknowledgement stops at [ACKNOWLEDGED] and **can never become [COMPLETED]** — the
 * firmware's ACK means "the command was accepted", not "the wheels reached the target". Collapsing the
 * two is how a Runtime ends up reporting a move that never happened.
 */
enum class MotionTaskState {
    /** Built, not yet on the wire. */
    CREATED,
    /** `MOVECOUNTS` sent, no reply yet. */
    DISPATCHED,
    /** The body accepted the command. Authorisation only; says nothing about progress. */
    ACKNOWLEDGED,
    /** A `GOALSTATUS` receipt reported the goal running or settling. */
    EXECUTING,
    /** Verified completion: matching boot/session/epoch/origin seq, `ENCODER_SETTLED`, in tolerance. */
    COMPLETED,
    /** The firmware reported a fault, or the plan was refused. */
    FAILED,
    /** The 30 s hard cap elapsed. */
    TIMEOUT,
    /** Cut short by STOP, cancel, a lease lapse or another owner. */
    CANCELLED,
    /** Feedback stopped arriving while the task still believed it was running. */
    LOST,
}

/**
 * Whether a STOP was actually confirmed.
 *
 * [REQUESTED] means the frame was sent; only [ACKNOWLEDGED] means the body's monotonic stop counter
 * moved, which is the sole evidence that output was cut. An accepted STOP frame is not that evidence.
 */
enum class StopPhase { NOT_REQUESTED, REQUESTED, ACKNOWLEDGED }

/** Terminal (or last observed) result of a count-goal task. */
data class MotionTaskOutcome(
    val state: MotionTaskState,
    val detail: String,
    val source: MotionSource,
    val progress: List<Int>? = null,
    val stopPhase: StopPhase = StopPhase.NOT_REQUESTED,
) {
    val completed: Boolean get() = state == MotionTaskState.COMPLETED

    /**
     * Whether this run is software evidence only. [MotionSource.PHYSICAL] is refused at construction,
     * so this is true for every outcome this class can produce — it exists so callers cannot silently
     * forget to label a simulated run.
     */
    val simulated: Boolean get() = source.simulated
}

/** The firmware identity a goal is authorised under; every reply is bound to all three. */
data class CountGoalIdentity(val boot: Long, val session: Long, val epoch: Long)

/**
 * Runs one [DistanceCounts.Plan.Move] to a correlated completion or failure over a
 * [CountGoalEndpoint], using [CountGoalDriver] for the wire rules.
 *
 * This is the adapter the Runtime needs, and nothing more: it adds task lifecycle, cancellation and
 * staleness handling on top of the driver rather than a second command language or a parallel
 * executor. The driver still owns sequence numbering, renewal timing, late-reply rejection and the
 * boot/session/epoch binding; this class only decides what the *task* is doing.
 *
 * Three bounds are enforced here that the driver cannot see:
 *
 * - **Progress must keep arriving.** A body that answers renewals but never sends a `GOALSTATUS`
 *   receipt keeps the lease alive indefinitely; without [PROGRESS_STALE_MS] such a task would run to
 *   the 30 s cap while the Runtime showed it as moving. A renewal ACK does **not** refresh this bound.
 * - **Cancellation stops the body, not just the loop.** [cancel] sets the terminal flag and sends
 *   `STOP` immediately, so a caller cancelling from another thread does not wait for the next poll.
 * - **STOP is confirmed by the stop counter.** [stopAndConfirm] reports [StopPhase.ACKNOWLEDGED] only
 *   when the counter advanced; a missing confirmation stays [StopPhase.REQUESTED].
 */
class CountGoalTask(
    private val endpoint: CountGoalEndpoint,
    private val identity: CountGoalIdentity,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pollMs: Long = DEFAULT_POLL_MS,
    /**
     * Whether this task still owns the body.
     *
     * A superseded task must not send `STOP`: the owner has already cut the endpoint, and a late stop
     * from the old run would cut whatever started in its place. The owner supplies this predicate; a
     * standalone task defaults to always-current.
     */
    private val current: () -> Boolean = { true },
    /**
     * The link's W1 sequence allocator, when the transport shares one sequence space with its own
     * control frames (a real ESP socket does). `null` keeps the driver's private counter.
     */
    private val sequenceAllocator: (() -> Long)? = null,
    /**
     * Firmware clock for the absolute expiry on every `MOVECOUNTS`/`RENEWCOUNTS`.
     *
     * Defaulted from the endpoint, because the endpoint is the evidence of what the wire is. A body
     * that cannot name the firmware clock refuses the goal (`FIRMWARE_CLOCK_UNAVAILABLE`) instead of
     * sending the host clock as a firmware deadline; an in-process model returns its own clock.
     */
    private val firmwareNow: () -> Long? = { endpoint.firmwareNow() },
) {
    init {
        // A real body cannot be driven from this package while the count target is unqualified.
        require(endpoint.source != MotionSource.PHYSICAL) {
            "PHYSICAL count-goal tasks are not authorised: COUNT_TARGET_HARDWARE_QUALIFIED=false"
        }
        require(identity.boot > 0 && identity.session > 0 && identity.epoch > 0) { "identity must be positive" }
        require(pollMs in 1..DEFAULT_LEASE_MS / 2) { "poll interval must be within half a lease" }
    }

    val source: MotionSource get() = endpoint.source

    @Volatile
    private var cancelled = false

    /**
     * The phase this task has reached, observable while it runs.
     *
     * It exists so the ACK-is-not-completion rule is *checkable* rather than implied: an accepted
     * `MOVECOUNTS` lifts the task to [MotionTaskState.ACKNOWLEDGED] and stops there, and only a
     * `GOALSTATUS` receipt that carried progress moves it to [MotionTaskState.EXECUTING]. A caller
     * that reads `ACKNOWLEDGED` and concludes the move finished would be reading the wrong field —
     * [MotionTaskOutcome.completed] is the only completion answer.
     */
    @Volatile
    var phase: MotionTaskState = MotionTaskState.CREATED
        private set

    /**
     * Local cancel. Sends `STOP` immediately so the body is cut without waiting for the next poll.
     *
     * A task that no longer owns the body only sets its own flag: sending `STOP` then would cut the
     * run that replaced it.
     */
    fun cancel() {
        cancelled = true
        if (current()) runCatching { endpoint.stop() }
    }

    /**
     * Drive the goal to a terminal outcome.
     *
     * Suspends between polls; cancellation of the calling coroutine also stops the body before the
     * exception propagates, so a caller that is cancelled cannot leave the endpoint driving.
     */
    suspend fun run(plan: DistanceCounts.Plan.Move, leaseMs: Long = CountGoalDriver.DEFAULT_LEASE_MS): MotionTaskOutcome {
        val driver = CountGoalDriver(identity.session, identity.epoch, identity.boot, clock, sequenceAllocator,
            firmwareNow = firmwareNow)
        // A cancel that landed before `run()` was entered must still keep the goal off the wire; the
        // check in the try block below covers the window after this point.
        if (cancelled) driver.cancel()
        val stopBaseline = endpoint.stopCounter()
        val startedAt = clock()
        var lastProgressAt = startedAt
        var progress: List<Int>? = null

        fun finish(terminal: MotionTaskState, detail: String, stopPhase: StopPhase): MotionTaskOutcome {
            phase = terminal
            return MotionTaskOutcome(terminal, detail, source, progress, stopPhase)
        }

        suspend fun halt(terminal: MotionTaskState, detail: String): MotionTaskOutcome {
            driver.cancel()
            return finish(terminal, detail, stopAndConfirm(stopBaseline))
        }

        try {
            // Ownership is checked before the first frame, not only before each renewal: a body that
            // was stopped between planning and dispatch must not receive a goal at all. The local
            // cancel flag is checked in the same place for the same reason — a directly cancelled task
            // must not put a goal on the wire and then immediately stop it. On the production path
            // `cancel()` is only reached through `body.stop()`, which bumps the generation first, so
            // this is the second of two independent guarantees rather than the only one.
            if (!current()) return finish(MotionTaskState.CANCELLED, "SUPERSEDED", StopPhase.NOT_REQUESTED)
            if (cancelled) return halt(MotionTaskState.CANCELLED, "CANCELLED_BY_CALLER")
            when (val first = driver.start(plan, leaseMs)) {
                is CountGoalDriver.Next.Halted -> return halt(MotionTaskState.FAILED, first.reason)
                is CountGoalDriver.Next.Send -> {
                    phase = MotionTaskState.DISPATCHED
                    // The first frame's reply is deliberately not required: a missing ACK authorises
                    // nothing and completes nothing, so the loop below keeps renewing until the lease
                    // either takes or lapses.
                    val reply = exchange(first.frame)
                    val value = reply?.let { driver.onReply(it, endpoint.stopCounter()) }
                    if (value != null) {
                        when (value) {
                            GoalOutcome.Value.Done ->
                                return finish(MotionTaskState.COMPLETED, "ENCODER_SETTLED", StopPhase.NOT_REQUESTED)
                            GoalOutcome.Value.Stopped ->
                                return finish(MotionTaskState.CANCELLED, "STOPPED", stopAndConfirm(stopBaseline))
                            is GoalOutcome.Value.Failed -> return halt(MotionTaskState.FAILED, value.reason)
                            is GoalOutcome.Value.InProgress -> {
                                phase = MotionTaskState.EXECUTING
                                progress = value.progress
                                lastProgressAt = clock()
                            }
                        }
                    }
                }
                CountGoalDriver.Next.Wait -> Unit
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                if (cancelled) return halt(MotionTaskState.CANCELLED, "CANCELLED_BY_CALLER")

                when (val next = driver.next()) {
                    is CountGoalDriver.Next.Halted -> {
                        // AUTHORIZATION_LAPSED is the driver's name for "no fresh reply arrived in
                        // time"; that is stale feedback, not an ordinary cancel.
                        return when (next.reason) {
                            "AUTHORIZATION_LAPSED" -> halt(MotionTaskState.LOST, "FEEDBACK_STALE")
                            "TARGET_TIMEOUT" -> halt(MotionTaskState.TIMEOUT, "TARGET_TIMEOUT")
                            "REJECTED_LOCALLY" -> halt(MotionTaskState.FAILED, "REJECTED_LOCALLY")
                            else -> halt(MotionTaskState.CANCELLED, next.reason)
                        }
                    }
                    is CountGoalDriver.Next.Send -> {
                        val reply = exchange(next.frame)
                        val value = reply?.let { driver.onReply(it, endpoint.stopCounter()) }
                        if (value == null) {
                            // A well-formed reply that carried no goal state is an ACK: it extends
                            // authorisation and may lift DISPATCHED to ACKNOWLEDGED, and it must not
                            // touch progress freshness.
                            if (phase == MotionTaskState.DISPATCHED && accepted(reply, next.seq)) {
                                phase = MotionTaskState.ACKNOWLEDGED
                            }
                        } else {
                            when (value) {
                                is GoalOutcome.Value.InProgress -> {
                                    phase = MotionTaskState.EXECUTING
                                    progress = value.progress
                                    lastProgressAt = clock()
                                }
                                GoalOutcome.Value.Done ->
                                    return finish(MotionTaskState.COMPLETED, "ENCODER_SETTLED", StopPhase.NOT_REQUESTED)
                                GoalOutcome.Value.Stopped ->
                                    return finish(MotionTaskState.CANCELLED, "STOPPED", stopAndConfirm(stopBaseline))
                                is GoalOutcome.Value.Failed ->
                                    return halt(MotionTaskState.FAILED, value.reason)
                            }
                        }
                    }
                    CountGoalDriver.Next.Wait -> Unit
                }

                // Renewal ACKs are explicitly excluded: only a GOALSTATUS-derived outcome refreshes
                // this bound, otherwise a body that acknowledges forever looks healthy forever.
                if (clock() - lastProgressAt > PROGRESS_STALE_MS) {
                    return halt(MotionTaskState.LOST, "FEEDBACK_STALE")
                }
                delay(pollMs)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // A cancelled caller must not leave the body driving. Best effort, never throws.
            driver.cancel()
            phase = MotionTaskState.CANCELLED
            if (current()) runCatching { endpoint.stop() }
            throw e
        }
    }

    private fun exchange(frame: String): ByteArray? = runCatching { endpoint.exchange(frame) }.getOrNull()

    /** Whether a reply is a well-formed ACK for [seq] — authorisation only, never completion. */
    private fun accepted(reply: ByteArray?, seq: Long): Boolean {
        val parsed = reply?.let { EspBleProtocol.commandReply(it) } ?: return false
        // All four bindings are checked: a reply from another session or epoch is not an answer to
        // this goal, even when its seq happens to match.
        return parsed.ok && parsed.sequence == seq && parsed.boot == identity.boot &&
            parsed.session == identity.session && parsed.epoch == identity.epoch
    }

    /**
     * Send `STOP` and wait, briefly, for the stop counter to advance.
     *
     * STOP itself never waits for an acknowledgement to take effect: the local cut happens first, and
     * the counter is only read afterwards to describe what happened.
     */
    private suspend fun stopAndConfirm(baseline: Long): StopPhase {
        // A superseded task must not stop the body: the owner already did, and a late stop here would
        // cut the run that replaced it.
        if (!current()) return StopPhase.NOT_REQUESTED
        runCatching { endpoint.stop() }
        val deadline = clock() + STOP_CONFIRM_MS
        while (clock() <= deadline) {
            if (endpoint.stopCounter() > baseline) return StopPhase.ACKNOWLEDGED
            delay(STOP_POLL_MS)
        }
        return StopPhase.REQUESTED
    }

    companion object {
        /** Renewal is due at half a 250 ms lease, so a poll this size always leaves room to read. */
        const val DEFAULT_POLL_MS = 40L

        /** Progress must arrive at least this often; a renewal ACK does not count. */
        const val PROGRESS_STALE_MS = 2_000L

        /** How long a STOP waits for the monotonic counter before reporting an unconfirmed request. */
        const val STOP_CONFIRM_MS = 500L
        const val STOP_POLL_MS = 20L

        /** The driver's lease ceiling, re-exported so callers do not need a second import. */
        const val DEFAULT_LEASE_MS = CountGoalDriver.DEFAULT_LEASE_MS
    }
}
