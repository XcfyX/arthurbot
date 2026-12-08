package dev.mibot.core.motion

/**
 * The one thing a real link has to provide for [HilCountGoalEndpoint]: carry a W1 frame and hand back
 * **that frame's** reply.
 *
 * This is not a protocol. The frame text is already built by [CountGoalDriver] through
 * [dev.mibot.core.link.EspLinkProtocol] and the reply is already parsed by
 * [dev.mibot.core.ble.EspBleProtocol]; the transport only moves bytes and, crucially, keeps replies
 * correlated with the sequence number that asked for them.
 *
 * Correlation is the transport's job because a real link (Wi-Fi socket, BLE characteristic, serial
 * bridge) delivers replies asynchronously and out of order. The endpoint cannot tell a fresh lease
 * extension from a stale one after the fact, so a transport that returns "the most recent reply" would
 * let an old `RENEWCOUNTS` acknowledgement authorise a new lease. [awaitReply] therefore takes the
 * sequence number and must return only the reply whose `seq` equals it.
 *
 * Implementations must be safe to call from the motion coroutine while [cut] is called from the STOP
 * path on another thread.
 */
interface CountGoalFrameTransport {
    /**
     * Put one frame on the wire.
     *
     * @return the sequence number carried by [frame] when it was sent, or `0` when it could not be sent
     *   (no session, closed link, refused locally). The caller treats `0` as "no answer this poll",
     *   which is the ordinary dropped-reply case rather than an error.
     */
    fun send(frame: String): Long

    /**
     * Wait for the reply to [sequence].
     *
     * @return the reply bytes for exactly that sequence, or `null` when nothing arrived within
     *   [timeoutMs]. A reply for any other sequence must never be substituted — a stale frame's bytes
     *   would look like a fresh authorisation.
     */
    fun awaitReply(sequence: Long, timeoutMs: Long): ByteArray?

    /**
     * The body's monotonic stop counter.
     *
     * This is the only evidence that output was cut: an accepted `STOP` frame is not. A transport that
     * cannot report it must return a value that never advances, so a stop stays unconfirmed rather
     * than being claimed.
     */
    fun stopCounter(): Long

    /**
     * The firmware's own millisecond clock, or `null` when the link cannot state it.
     *
     * The absolute expiry on `MOVECOUNTS`/`RENEWCOUNTS` is validated by the firmware against this
     * clock, so a link that does not know it must let the goal be refused instead of sending an
     * Android monotonic value that would be rejected or timed differently.
     */
    fun firmwareNow(): Long? = null

    /**
     * Cut output.
     *
     * Must return without waiting for any acknowledgement — STOP has to work without a reply, without
     * the brain and without the task finishing. A transport with a wire emits its `STOP` frame here on
     * a best-effort basis; one without a wire only cuts locally.
     */
    fun cut()
}
