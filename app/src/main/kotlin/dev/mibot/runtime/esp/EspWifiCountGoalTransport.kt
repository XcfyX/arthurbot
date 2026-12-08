package dev.mibot.runtime.esp

import dev.mibot.core.motion.CountGoalFrameTransport
import dev.mibot.core.motion.CountGoalIdentity
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The control side of an ESP link, as the count-goal transport is allowed to see it.
 *
 * This is the whole coupling between core motion and the app's link: four calls, no Android types, no
 * state flow, no protocol. [EspWifiCountGoalTransport] implements [CountGoalFrameTransport] on top of
 * it; the real implementation forwards to `EspWifiClient` and is deliberately a separate step that
 * needs a device window.
 */
interface EspCountGoalControl {
    /** The firmware boot/session/epoch the goal is authorised under, or `null` when not connected. */
    fun identity(): CountGoalIdentity?

    /**
     * Put one W1 frame on the control socket.
     *
     * @return the sequence the frame was sent under, or `0` when it could not be sent. The frame text
     *   already carries `W1 <session> <epoch> <seq> <command>`; a link that renumbers it must return the
     *   sequence it actually used, because that is the one the reply will carry.
     *
     * The reply may be delivered through [EspWifiCountGoalTransport.deliverAck] at any point after the
     * frame is written, **including from inside this call**: the transport registers the sequence from
     * the frame text before it writes, so a reply that beats the write is still matched.
     */
    fun sendFrame(frame: String): Long

    /** The `stopCounter` last reported in telemetry, or `null` when the firmware does not report one. */
    fun reportedStopCounter(): Long?

    /**
     * Cut output.
     *
     * Must return without waiting for an acknowledgement: STOP has to work without a reply, without the
     * brain and without the task finishing.
     */
    fun cutNow()
}

/** Route full ACK envelopes and compact GOALSTATUS replies without treating ACK as completion. */
internal fun routeCountGoalReply(bytes: ByteArray, sink: ((ByteArray, Long, Long) -> Unit)?) {
    if (sink == null) return
    val reply = dev.mibot.core.ble.EspBleProtocol.commandReply(bytes) ?: return
    sink(bytes, reply.sequence, reply.boot)
}

/**
 * `CountGoalFrameTransport` over a real ESP link.
 *
 * The contract is the core one, unchanged — this class adds no protocol and no behaviour of its own, it
 * only wires the four calls and the two correlation rules in [CountGoalReplyRouter] to them:
 *
 * - [awaitReply] returns the bytes for exactly the sequence asked for, never a substitute.
 * - [stopCounter] never advances on an unknown or lower value; it is monotonic for the link's lifetime.
 * - [cut] never waits for an acknowledgement.
 *
 * ### Registration happens before the write
 *
 * A reply arrives on the socket's callback thread and can land at any instant, including before
 * [EspCountGoalControl.sendFrame] has returned. If the sequence were only registered afterwards, that
 * reply would look like one nobody asked for and be discarded — and on a fast link that is the *normal*
 * case, not a rare race. So [send] reads the sequence out of the frame text (it is already there: the
 * frame is `W1 <session> <epoch> <seq> <command>`) and registers it first. A link that renumbers hands
 * back the sequence it actually used, and that one replaces the declared one.
 *
 * ### The one wait, and why it is bounded
 *
 * [awaitReply] does wait for up to `timeoutMs`, because the core seam is synchronous per frame while the
 * reply arrives asynchronously. The wait is a condition wait released by [deliverAck] and woken by
 * [cut]/[reset]; it is capped by the endpoint's own reply timeout, which
 * [dev.mibot.core.motion.HilCountGoalEndpoint] already bounds at 200 ms — inside the 250 ms lease.
 * Nothing here loops on a socket read: a link that is not delivering simply times out, exactly as a
 * dropped reply would.
 *
 * ### Where its telemetry may go
 *
 * [staleReplies], [unansweredFrames] and [lastReplyAgeMs] are endpoint-local diagnostics, as in the core
 * endpoint. They are **not** written into `EspWifiState`, the telemetry frame or the host protocol; if
 * the console wants them, that is added once in the telemetry layer, not here.
 *
 * ### What this does not do
 *
 * It does not open the link, does not take ownership, does not arm anything and does not raise
 * `COUNT_TARGET_HARDWARE_QUALIFIED`. A run through it is a real link in front of a body whose output the
 * firmware would still cut — HIL, never device acceptance, and the body stays labelled simulated.
 */
class EspWifiCountGoalTransport(
    private val identity: CountGoalIdentity,
    private val control: EspCountGoalControl,
    /**
     * Monotonic milliseconds, never the wall clock. A timeout and a lease are elapsed-time
     * quantities: an NTP correction or the user moving the clock could otherwise stretch or
     * collapse the wait. `System.nanoTime` is monotonic on the JVM and needs no Android type.
     */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /**
     * The firmware's own millisecond clock, when the link knows it (see `EspCountGoalControl`).
     * Without it a count-goal expiry would be an Android monotonic value the firmware cannot
     * compare against its own `millis()`, so the transport reports "unknown" and the goal is
     * refused instead of being sent with a wrong deadline.
     */
    private val firmwareNowMs: (() -> Long?)? = null,
) : CountGoalFrameTransport {

    private val router = CountGoalReplyRouter(identity)
    private val stops = MonotonicStopCounter()

    private val waitLock = ReentrantLock()
    private val arrived = waitLock.newCondition()

    private val unanswered = AtomicLong()

    /**
     * Bumped by [cut] and [reset]. A wait that started before the bump can never be answered — the lease
     * it was reading for no longer exists — so it returns immediately instead of burning the rest of its
     * timeout on a reply that has nowhere to go.
     */
    private val generation = AtomicLong()

    @Volatile
    private var lastReplyAt = Long.MIN_VALUE

    /** Replies that arrived for a foreign identity or an unasked-for sequence. Diagnostics only. */
    val staleReplies: Long get() = router.staleReplies

    /** Frames sent but not answered. Diagnostics only, cumulative for the link's lifetime. */
    val unansweredFrames: Long get() = unanswered.get()

    /** Milliseconds since the last accepted reply, or `-1` when none arrived. Diagnostics only. */
    val lastReplyAgeMs: Long
        get() = lastReplyAt.let { at -> if (at == Long.MIN_VALUE) -1L else (clock() - at).coerceAtLeast(0L) }

    override fun send(frame: String): Long {
        // The link must still be the one this transport was built for: a session renewal renumbers from
        // zero and a reboot voids every lease, so a frame sent under a different identity would be
        // answered under an identity the endpoint discards anyway. Refuse rather than pretend.
        if (runCatching { control.identity() }.getOrNull() != identity) return 0
        val declared = declaredSequence(frame)
        if (declared <= 0L) return 0

        // Before the write, not after: the reply can be here before `sendFrame` returns.
        router.track(declared)
        val sent = runCatching { control.sendFrame(frame) }.getOrDefault(0L)
        if (sent == declared) return sent

        // The link refused the frame, or renumbered it. Either way the declared slot is not the one that
        // will be answered, and leaving it behind would make every later reply for it look stale.
        router.forget(declared)
        if (sent <= 0L) return 0
        router.track(sent)
        return sent
    }

    override fun awaitReply(sequence: Long, timeoutMs: Long): ByteArray? {
        val deadline = clock() + timeoutMs.coerceAtLeast(0L)
        val startedIn = generation.get()
        waitLock.withLock {
            while (true) {
                router.awaitReply(sequence)?.let {
                    lastReplyAt = clock()
                    return it
                }
                // A cut while this wait was in flight: there is nothing left to answer, and counting it
                // as an unanswered frame would blame the link for a deliberate stop.
                if (generation.get() != startedIn) return null
                val remaining = deadline - clock()
                if (remaining <= 0L) {
                    unanswered.incrementAndGet()
                    return null
                }
                arrived.await(remaining, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * Feed one control-socket message to the router.
     *
     * Call this from the link's message callback, with the whole message and the `seq` from its `ack`
     * object — `0` when it has none. A ready waiter wakes immediately; otherwise the reply is held under
     * its own sequence and only that sequence may take it.
     *
     * @return `true` when the message carried an `ack` that was accepted or counted as stale, `false`
     *   when it carried none (an ordinary telemetry-only message, not a lost reply).
     */
    fun deliverAck(bytes: ByteArray, sequence: Long, boot: Long): Boolean {
        val accepted = router.onReply(bytes, sequence, boot)
        if (accepted) waitLock.withLock { arrived.signalAll() }
        return accepted
    }

    override fun stopCounter(): Long {
        val reported = runCatching { control.reportedStopCounter() }.getOrNull()
        return stops.observe(reported)
    }

    /** The firmware deadline domain; null until the link has a telemetry-derived clock bound. */
    override fun firmwareNow(): Long? = runCatching { firmwareNowMs?.invoke() }.getOrNull()

    /**
     * Cut output. Never waits for an acknowledgement.
     *
     * In-flight frames are dropped without being counted: they belong to a lease that no longer exists,
     * and blaming the link for a deliberate cut would make the diagnostics useless. A wait in flight is
     * woken and returns `null` without counting — it is a stopped goal, not a lost reply.
     */
    override fun cut() {
        runCatching { control.cutNow() }
        router.dropAll()
        generation.incrementAndGet()
        waitLock.withLock { arrived.signalAll() }
    }

    /** Forget in-flight frames and the published stop count; the link is gone. */
    fun reset() {
        router.dropAll()
        stops.clear()
        lastReplyAt = Long.MIN_VALUE
        generation.incrementAndGet()
        waitLock.withLock { arrived.signalAll() }
    }

    /** The `seq` a W1 frame declares, or `0` when the frame is not one this transport can carry. */
    private fun declaredSequence(frame: String): Long {
        val tokens = frame.trim().split(' ')
        if (tokens.size < 4 || tokens[0] != "W1") return 0L
        return tokens[3].toLongOrNull() ?: 0L
    }
}
