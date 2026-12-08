package dev.mibot.runtime.esp

import dev.mibot.core.motion.CountGoalIdentity

/**
 * The correlation rules behind the app-side `CountGoalFrameTransport`.
 *
 * Kept out of [EspWifiClient] and away from Android types so the part that can actually be wrong —
 * "which reply belongs to which frame" — is a pure function that runs in a plain JVM test.
 *
 * Two rules decide everything here, and both exist so a stale reply can never be read as a fresh one:
 *
 * 1. **A reply belongs to exactly one sequence.** [accept] hands back bytes only for the sequence that
 *    asked. A reply for another sequence is held for *its* waiter (it may still arrive before that
 *    waiter asks) and is never substituted. Returning "the latest reply" is exactly how an old
 *    `RENEWCOUNTS` acknowledgement would authorise a lease that no longer exists.
 * 2. **Identity is part of the match.** A reply whose boot, session or epoch differs from the one the
 *    goal was authorised under describes a body that is no longer there — after a reboot its counter
 *    restarts at zero, after a session renewal its leases are void. Such a reply is discarded and
 *    counted in [staleReplies], never returned.
 *
 * Bounded on purpose: at most [MAX_PENDING] unanswered frames are held, because on a silent link every
 * poll would otherwise add a slot that is never filled. The oldest is dropped first — the motion task
 * has already stopped waiting for it.
 *
 * ### Safety
 *
 * All state is guarded by one lock: the motion coroutine calls [send] and [awaitReply], the socket's
 * callback coroutine calls [onReply], and the STOP path may call [dropAll] from a third thread. None of
 * the calls block on an acknowledgement.
 *
 * This class has no effect on a real robot by itself: it decides which bytes reach the driver. The
 * output cut is the firmware's, and `MotionSource` here stays [dev.mibot.core.motion.MotionSource.HIL].
 */
class CountGoalReplyRouter(private val identity: CountGoalIdentity) {

    init {
        require(identity.boot > 0 && identity.session > 0 && identity.epoch > 0) { "identity must be positive" }
    }

    private val lock = Any()
    /** Replies that arrived before their waiter asked, keyed by sequence. Guarded by [lock]. */
    private val replies = LinkedHashMap<Long, ByteArray>()
    /** Sequences sent but not yet answered. Guarded by [lock]. */
    private val outstanding = LinkedHashSet<Long>()
    private var stale = 0L
    private var unanswered = 0L

    /** Replies discarded for a foreign sequence identity or outside any outstanding frame. */
    val staleReplies: Long get() = synchronized(lock) { stale }

    /** Frames that timed out or were dropped without a reply. */
    val unansweredFrames: Long get() = synchronized(lock) { unanswered }

    /** Register [sequence] as sent, so its reply is accepted when it arrives. */
    fun track(sequence: Long) = synchronized(lock) {
        if (sequence <= 0L) return@synchronized
        outstanding += sequence
        while (outstanding.size > MAX_PENDING) {
            val oldest = outstanding.first()
            outstanding.remove(oldest)
            replies.remove(oldest)
            unanswered++
        }
    }

    /**
     * Take the reply for [sequence], exactly as the link carried it.
     *
     * @return the bytes for that sequence, or `null` when nothing has arrived for it *yet*. Asking
     *   repeatedly is safe: a waiter that polls is not consuming the registration, so a reply that
     *   arrives between two asks is still matched to it rather than counted as stale. Only taking the
     *   bytes retires the sequence — a duplicate reply afterwards is stale by definition.
     */
    fun awaitReply(sequence: Long): ByteArray? = synchronized(lock) {
        if (sequence <= 0L) return@synchronized null
        val bytes = replies.remove(sequence)
        if (bytes != null) outstanding.remove(sequence)
        bytes
    }

    /**
     * Offer one control-socket message to the router.
     *
     * @param bytes the whole message as received; the caller does not have to extract the `ack` object.
     * @param sequence the `seq` inside that message's `ack`, or `0` when it carries none. A message with
     *   no `ack` (telemetry-only) is ignored silently — it is not a lost reply.
     * @param boot the `boot` that reply was issued under; must match the authorised boot.
     * @param bytes the whole message, parsed for the session/epoch triple so a reply from a renewed
     *   session or a superseded epoch is stale even when its sequence number matches.
     * @return `true` when the reply was held for a waiter (or discarded as stale), `false` when the
     *   message carried no `ack` at all.
     */
    fun onReply(bytes: ByteArray, sequence: Long, boot: Long): Boolean = synchronized(lock) {
        if (sequence <= 0L) return@synchronized false
        // The comment above promises a boot/session/epoch triple; boot alone let a reply from the
        // previous session (SESSION_RENEW renumbers from zero) satisfy a waiter in the new one.
        // Parse the identity out of the same envelope rather than trusting the caller's two fields.
        val reply = dev.mibot.core.ble.EspBleProtocol.commandReply(bytes)
        val foreignIdentity = reply == null || reply.boot != identity.boot ||
            reply.session != identity.session || reply.epoch != identity.epoch ||
            reply.sequence != sequence
        if (foreignIdentity || !outstanding.contains(sequence) && !replies.containsKey(sequence)) {
            // Unasked-for and foreign replies never overwrite a waiter's slot.
            stale++
            return@synchronized true
        }
        replies[sequence] = bytes
        while (replies.size > MAX_PENDING) replies.remove(replies.keys.first())
        true
    }

    /**
     * Forget one registered sequence without counting it.
     *
     * Used when the link did not send under the sequence the frame declared — the slot that was reserved
     * for it will never be answered, and leaving it behind would make a later reply for that number look
     * stale for the wrong reason.
     */
    fun forget(sequence: Long) = synchronized(lock) {
        outstanding.remove(sequence)
        replies.remove(sequence)
    }

    /**
     * Forget every frame in flight, without counting them. Used on STOP and on disconnect: those frames
     * belong to a lease that no longer exists, and calling them "unanswered" would blame the link for a
     * deliberate cut.
     */
    fun dropAll() = synchronized(lock) {
        outstanding.clear()
        replies.clear()
    }

    companion object {
        /** Bounded so a silent link cannot grow this without end; 16 covers a lease's whole renewal run. */
        const val MAX_PENDING = 16
    }
}

/**
 * What a [CountGoalStopCounter] has been allowed to publish.
 *
 * A device value is only a *candidate*. The published value advances when the candidate is strictly
 * larger, and never otherwise — a board that reboots restarts its counter at zero, and forwarding that
 * decrease would look like a *fresh* stop confirmation to a task comparing against a baseline. The
 * published value is therefore monotonic for the lifetime of the link, and "unknown" (no telemetry
 * `stopCounter` field yet, or cleared on disconnect) simply never advances it.
 */
internal class MonotonicStopCounter {
    private var published = UNKNOWN

    /** Observe a candidate from the device. `null` means "not reported". */
    fun observe(candidate: Long?): Long {
        if (candidate != null && candidate > published) published = candidate
        return published
    }

    /** Forget what was published — the link is gone, so the next value must be earned again. */
    fun clear() {
        published = UNKNOWN
    }

    val value: Long get() = published

    companion object {
        /**
         * Not `0`: zero is a value a real board reports, and a caller comparing against a baseline must
         * be able to tell "nothing published yet" from "published zero".
         */
        const val UNKNOWN = -1L
    }
}
