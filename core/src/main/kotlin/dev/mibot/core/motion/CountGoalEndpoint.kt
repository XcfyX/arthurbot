package dev.mibot.core.motion

/**
 * The narrow seam between [CountGoalDriver] and whatever answers a W1 frame.
 *
 * This is deliberately *not* a new transport protocol. [CountGoalDriver] already builds the frozen
 * `MOVECOUNTS` / `RENEWCOUNTS` / `GOALSTATUS` grammar and [dev.mibot.core.link.EspLinkProtocol] already
 * validates it, so an endpoint only has to carry a frame and hand back the bytes the body replied
 * with. Adding a second command language on top would be a third execution stack.
 *
 * Implementations must be **synchronous per frame**: [exchange] returns the reply that belongs to the
 * frame just sent, or `null` when nothing came back. That keeps the lease arithmetic testable, because
 * a dropped reply is the ordinary "no answer this poll" case rather than an exception. A real
 * transport that receives replies asynchronously must buffer them and return the one matching the
 * requested frame; returning a stale frame's bytes would let an old lease extension look fresh.
 */
interface CountGoalEndpoint {
    /** Which body this endpoint models. Only non-[MotionSource.PHYSICAL] sources are constructible. */
    val source: MotionSource

    /**
     * The body's monotonic stop counter. A stop is confirmed only by this advancing — an accepted
     * `STOP` frame is not evidence that output was cut.
     */
    fun stopCounter(): Long

    /** Send one frame and return its reply bytes, or `null` when the body did not answer in time. */
    fun exchange(frame: String): ByteArray?

    /**
     * The firmware's own millisecond clock (`millis()`, unsigned), or `null` when this endpoint
     * cannot state it.
     *
     * Every motion frame carries an absolute expiry the firmware compares against that clock, so
     * the host clock is not a valid substitute for a real wire: an Android monotonic value can be
     * rejected as malformed or, worse, accepted at the wrong moment. A goal is refused locally
     * when this returns `null`; an in-process model that deliberately shares one clock with the
     * driver returns that clock.
     */
    fun firmwareNow(): Long? = null

    /**
     * Cut output locally. Must not block on an acknowledgement: STOP has to work without a reply,
     * without the brain and without the task finishing.
     */
    fun stop()
}
