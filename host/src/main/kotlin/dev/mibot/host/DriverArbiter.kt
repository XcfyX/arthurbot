package dev.mibot.host

import dev.mibot.host.protocol.HostProtocol

/**
 * The single-driver seat.
 *
 * Many consoles may watch the telemetry, but exactly one holds the driver seat. The seat is keyed by
 * the paired token, so an HTTP-only console is governed by the same rules as a WebSocket one, and a
 * client cannot lose its seat by reconnecting.
 *
 * The arbiter only decides *who* may press and *when a press has gone stale*. It never stops
 * anything itself: it returns revocations and the caller applies them through the existing
 * `DualLinkController` / Runtime STOP paths. That keeps this class free of motor semantics and
 * testable with a fake clock.
 */
class DriverArbiter(
    private val now: () -> Long,
    private val holdTimeoutMs: Long = HostProtocol.DRIVER_HOLD_TIMEOUT_MS,
    private val idleTimeoutMs: Long = HostProtocol.DRIVER_IDLE_TIMEOUT_MS,
) {
    data class Seat(val token: String, val label: String, val sinceMs: Long) {
        override fun toString(): String =
            "Seat(token=${dev.mibot.core.security.Redaction.mask(token)}, label=$label, sinceMs=$sinceMs)"
    }

    sealed interface Claim {
        data class Granted(val seat: Seat) : Claim
        data class Busy(val ownerLabel: String) : Claim
    }

    /**
     * A seat that must be given up. [holdRevoked] tells the caller whether a press is currently
     * outstanding and therefore whether `endHold` has to run before anything else.
     */
    data class Revocation(val token: String, val reason: String, val holdRevoked: Boolean) {
        override fun toString(): String =
            "Revocation(token=${dev.mibot.core.security.Redaction.mask(token)}, reason=$reason, " +
                "holdRevoked=$holdRevoked)"
    }

    private var seat: Seat? = null
    private var held = false
    private var lastHoldAtMs = 0L
    private var lastActivityAtMs = 0L

    /**
     * Claims the seat for [token], or hands it back if [token] already holds it.
     *
     * When [implicit] is true and the seat is free, this also succeeds: a console that starts
     * pressing without calling `driver/claim` first takes the free seat rather than being refused.
     * It is the same outcome as calling claim and then pressing, and it never displaces an incumbent
     * — a second console still gets `Busy`. This exists because "press first, claim never" is a
     * natural client shape, and refusing it silently taught operators that remote driving was broken.
     */
    @Synchronized
    fun claim(token: String, label: String, implicit: Boolean = false): Claim {
        val current = seat
        if (current == null || current.token == token) {
            val at = now()
            val fresh = Seat(token, label, if (current?.token == token) current.sinceMs else at)
            seat = fresh
            lastActivityAtMs = at
            return Claim.Granted(fresh)
        }
        return Claim.Busy(current.label)
    }

    /** True when the seat is free, so a press from any console may take it. */
    @Synchronized
    fun seatIsFree(): Boolean = seat == null

    @Synchronized
    fun release(token: String, reason: String): Boolean {
        val current = seat ?: return false
        if (current.token != token) return false
        seat = null
        held = false
        lastHoldAtMs = 0L
        lastActivityAtMs = 0L
        return true
    }

    /** Records a hold/renew from the seat owner. Returns false when the caller is not the driver. */
    @Synchronized
    fun noteHold(token: String, ) : Boolean {
        if (seat?.token != token) return false
        val at = now()
        held = true
        lastHoldAtMs = at
        lastActivityAtMs = at
        return true
    }

    @Synchronized
    fun noteRelease(token: String): Boolean {
        if (seat?.token != token) return false
        held = false
        lastHoldAtMs = 0L
        lastActivityAtMs = now()
        return true
    }

    /** Any authenticated traffic from the seat owner keeps the seat alive. */
    @Synchronized
    fun noteActivity(token: String) {
        if (seat?.token == token) lastActivityAtMs = now()
    }

    /**
     * A driver's WebSocket went away. The seat is given up at once, because the console that was
     * pressing is no longer able to renew or release; leaving the seat claimed would strand it.
     */
    @Synchronized
    fun onSocketClosed(token: String): Revocation? {
        val current = seat ?: return null
        if (current.token != token) return null
        val wasHeld = held
        seat = null; held = false; lastHoldAtMs = 0L; lastActivityAtMs = 0L
        return Revocation(token, "WS_CLOSED", wasHeld)
    }

    @Synchronized
    fun tick(): List<Revocation> {
        val current = seat ?: return emptyList()
        val at = now()
        if (held && at - lastHoldAtMs > holdTimeoutMs) {
            held = false
            lastHoldAtMs = 0L
            // The seat survives a momentary gap: only the press is revoked, so a brief network stall
            // does not make the operator lose control to another console. The idle timer is
            // deliberately left alone — a watchdog tick is not traffic from the console.
            return listOf(Revocation(current.token, "HOLD_TIMEOUT", true))
        }
        if (at - lastActivityAtMs > idleTimeoutMs) {
            val wasHeld = held
            seat = null; held = false; lastHoldAtMs = 0L; lastActivityAtMs = 0L
            return listOf(Revocation(current.token, "IDLE_TIMEOUT", wasHeld))
        }
        return emptyList()
    }

    /**
     * Bookkeeping for a safety STOP issued by any paired console: the outstanding press is no longer
     * live. The caller performs the actual revocation through the app's STOP path; this only stops
     * the arbiter from believing a press is still running.
     */
    @Synchronized
    fun forceHoldRelease(reason: String): Revocation? {
        val current = seat ?: return null
        if (!held) return null
        held = false
        lastHoldAtMs = 0L
        lastActivityAtMs = now()
        return Revocation(current.token, reason, true)
    }

    @Synchronized
    fun isOwner(token: String): Boolean = seat?.token == token

    @Synchronized
    fun held(): Boolean = held

    @Synchronized
    fun seat(): Seat? = seat

    @Synchronized
    fun holdTimeout(): Long = holdTimeoutMs
}
