package dev.mibot.core.motion

import dev.mibot.core.ble.EspBleProtocol
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The **real link** endpoint: a [CountGoalEndpoint] whose frames go out over an actual ESP transport.
 *
 * It exists because the count-goal path was only ever exercised against
 * [SimulatedCountGoalEndpoint]; this is the same seam with a wire behind it. It adds no protocol and no
 * body stack: [CountGoalDriver] still builds `MOVECOUNTS` / `RENEWCOUNTS` / `GOALSTATUS`, the
 * transport still carries W1 text, and [CountGoalBodyService] is still an ordinary `BodyService`.
 *
 * Three rules define this class, and each exists to stop a specific way of reporting motion that never
 * happened:
 *
 * 1. **One frame in, that frame's reply out.** [CountGoalFrameTransport.awaitReply] is asked for the
 *    sequence just sent. A reply carrying another sequence, another boot, another session or another
 *    epoch is discarded and counted in [staleReplies] — it is never substituted, because an old
 *    `RENEWCOUNTS` acknowledgement returned as fresh would authorise a lease that no longer exists.
 *    Both ACK and `GOALSTATUS` frames are handed back **uninterpreted**; classifying them is
 *    [CountGoalDriver.onReply]'s job, and collapsing the two here is exactly how an accepted command
 *    would be mistaken for a completed move.
 * 2. **The stop counter is latched, never mirrored.** A device value is only a *candidate*: the
 *    endpoint keeps the last value it published and advances only when the device reports something
 *    strictly larger. A board that reboots restarts its counter at zero; forwarding that would look
 *    like a *new* stop confirmation to [CountGoalTask.stopAndConfirm], which compares against a
 *    baseline — a rollback is not evidence of anything. So the published value is monotonic for the
 *    lifetime of this endpoint and never decreases.
 * 3. **A missing reply is not an error.** When the transport cannot send, or nothing arrives within
 *    the timeout, [exchange] returns `null` and counts it in [unansweredFrames]. The driver's own
 *    lease and deadline arithmetic decides what that means; the endpoint does not invent a terminal
 *    state.
 *
 * [lastReplyAgeMs] is **diagnostics only**. It must never feed a terminal decision in
 * [CountGoalTask]: freshness of the *goal*, not of the link, is what decides completion, and completion
 * remains exactly `GOALSTATUS` + `COMPLETED` + `ENCODER_SETTLED` + settled delta.
 *
 * ### What this class does not authorise
 *
 * [source] is [MotionSource.HIL] — a real transport in front of a body whose output is still cut.
 * `COUNT_TARGET_HARDWARE_QUALIFIED` stays false, so `MotionSource.PHYSICAL` is still refused by
 * [CountGoalBodyService] and [CountGoalTask] at construction and the placeholder calibration (CPR 2800,
 * wheel Ø 43 mm, track 146 mm) still may not be used for physical acceptance. A successful run here is
 * **HIL evidence**, never device acceptance.
 */
class HilCountGoalEndpoint(
    private val transport: CountGoalFrameTransport,
    private val identity: CountGoalIdentity,
    private val replyTimeoutMs: Long = DEFAULT_REPLY_TIMEOUT_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : CountGoalEndpoint {
    init {
        require(identity.boot > 0 && identity.session > 0 && identity.epoch > 0) { "identity must be positive" }
        require(replyTimeoutMs in 1..MAX_REPLY_TIMEOUT_MS) { "reply timeout must be a bounded wait" }
    }

    /** A real link, but a body whose output is still cut. Never [MotionSource.PHYSICAL]. */
    override val source: MotionSource = MotionSource.HIL

    /** Pass-through only: the wire owns the clock, this endpoint never invents one. */
    override fun firmwareNow(): Long? = transport.firmwareNow()

    private val lock = Any()

    /** The highest stop count published so far; only ever moves forward. Guarded by [lock]. */
    private var confirmedStops = 0L

    /** Replies discarded because they did not belong to the frame in flight. */
    private val stale = AtomicLong()

    /** Frames that produced no reply within [replyTimeoutMs], including ones never sent. */
    private val unanswered = AtomicLong()

    /** When the last *matching* reply arrived; meaningful only while [sawReply]. Diagnostics only. */
    private val lastReplyAt = AtomicLong()

    /** Whether any matching reply has arrived. A zero timestamp is a real instant, not a sentinel. */
    private val sawReply = AtomicBoolean()

    val staleReplies: Long get() = stale.get()
    val unansweredFrames: Long get() = unanswered.get()

    /**
     * Milliseconds since the last matching reply, or `-1` when none has arrived yet.
     *
     * Reporting/staleness display only — see the class note: it is never a completion or stop signal.
     */
    val lastReplyAgeMs: Long
        get() = if (!sawReply.get()) -1L else (clock() - lastReplyAt.get()).coerceAtLeast(0L)

    /**
     * The latched stop count.
     *
     * The transport's value is treated as a candidate: a device reboot reporting `0` after this
     * endpoint has already published `7` must not look like a fresh confirmation, so the published
     * value stays `7`.
     */
    override fun stopCounter(): Long = synchronized(lock) {
        val candidate = runCatching { transport.stopCounter() }.getOrDefault(0L)
        if (candidate > confirmedStops) confirmedStops = candidate
        confirmedStops
    }

    override fun exchange(frame: String): ByteArray? {
        val sequence = runCatching { transport.send(frame) }.getOrDefault(0L)
        if (sequence <= 0L) {
            // Not on the wire at all: the ordinary "no answer this poll" case, not an error.
            unanswered.incrementAndGet()
            return null
        }
        val reply = runCatching { transport.awaitReply(sequence, replyTimeoutMs) }.getOrNull()
        if (reply == null) {
            unanswered.incrementAndGet()
            return null
        }
        // Identity gate only. The reply is returned exactly as received — ACK frames included — so the
        // driver sees what the body actually said and classifies it there.
        val parsed = EspBleProtocol.commandReply(reply)
        if (parsed == null || parsed.sequence != sequence || parsed.boot != identity.boot ||
            parsed.session != identity.session || parsed.epoch != identity.epoch
        ) {
            stale.incrementAndGet()
            return null
        }
        // Order matters for readers of lastReplyAgeMs: claim "seen" only after the timestamp is in.
        lastReplyAt.set(clock())
        sawReply.set(true)
        return reply
    }

    /** Cut output locally. Never waits for an acknowledgement. */
    override fun stop() {
        runCatching { transport.cut() }
    }

    companion object {
        /**
         * A reply is expected within one poll period of the task (40 ms), with room for one Wi-Fi
         * round trip and a retry. Anything longer would spend the 250 ms lease waiting.
         */
        const val DEFAULT_REPLY_TIMEOUT_MS = 120L

        /** Beyond this the wait stops being a poll and starts being a stall inside a lease. */
        const val MAX_REPLY_TIMEOUT_MS = 200L
    }
}
