package dev.mibot.host

import dev.mibot.host.protocol.TelemetryFrame

/**
 * Chassis hold revocation after a driver seat is released (B5e-04).
 *
 * Clearing the seat is bookkeeping; the motor may still be inside the ESP's 250 ms manual lease. A
 * second console that claims immediately can therefore send its own HOLD while the old one is still
 * live. This fence starts when the seat is released, asks the bridge to revoke the remote press, and
 * refuses new claims until either:
 *
 * - fresh firmware telemetry says no link owns the session (`owner == "NONE"`), reports zero wheel
 *   output, or the ESP link is gone; or
 * - the lease ceiling has elapsed with no further HOLD accepted. The firmware contract ends every
 *   manual lease within [leaseCeilingMs] (Safety.h LEASE_CEILING_MS = 250 ms), so this is a physical
 *   stop bound, not a UI delay.
 *
 * The fallback time is intentionally small and deterministic, so an unreachable/unparseable
 * telemetry stream cannot strand the seat forever.
 */
class ChassisReleaseFence(
    private val now: () -> Long,
    private val leaseCeilingMs: Long = 300L,
) {
    private var releasedAtMs = 0L
    private var stoppedReported = false
    /** Fresh telemetry reports nonzero wheel output; never let the time fallback override that. */
    private var movingReported = false
    private var lastFreshAtMs = 0L

    /** A seat release happened; carriage of the old remote press is no longer authorised. */
    @Synchronized
    fun onSeatReleased() {
        releasedAtMs = now()
        stoppedReported = false
        movingReported = false
        lastFreshAtMs = 0L
    }

    /** Feed the host's current telemetry; positive stop evidence clears the fence early. */
    @Synchronized
    fun observe(frame: TelemetryFrame) {
        if (releasedAtMs == 0L) return
        val esp = frame.esp
        if (esp.connection == "DISCONNECTED") {
            stoppedReported = true
            movingReported = false
            return
        }
        if (!esp.fresh) return
        lastFreshAtMs = now()
        val pwm = esp.pwm?.takeIf { it.size == 4 }
        movingReported = pwm != null && pwm.any { it != 0 }
        if (esp.owner == "NONE" || (pwm != null && pwm.all { it == 0 })) {
            // No session, or a live session at zero output: the chassis is not being driven.
            stoppedReported = true
            movingReported = false
        }
    }

    @Synchronized
    fun pending(): Boolean = releasedAtMs != 0L

    /**
     * True when the chassis is confirmed stopped and a new claim may be granted. Clearing is part of
     * this check: both the release path and the telemetry tick call it, and the release path must not
     * need a separate "tick happened" event.
     */
    @Synchronized
    fun canClaim(): Boolean {
        if (releasedAtMs == 0L) return true
        // A moving sample cannot be overridden by the time fallback, but it also stops being current
        // when telemetry goes stale: the firmware lease then bounds the motor, not the frozen sample.
        if (movingReported && now() - lastFreshAtMs > STALE_MOVING_MS) movingReported = false
        // The firmware lease ceiling is a fallback ONLY while no fresh sample says the wheels are
        // still outputting. A moving sample keeps the seat closed, however long it takes.
        val stopped = stoppedReported || (!movingReported && now() - releasedAtMs >= leaseCeilingMs)
        if (stopped) {
            releasedAtMs = 0L
            stoppedReported = false
            movingReported = false
            lastFreshAtMs = 0L
        }
        return stopped
    }

    private companion object {
        /** How long a fresh nonzero PWM sample remains current in the fence's decision. */
        const val STALE_MOVING_MS = 1_000L
    }

    fun refusalReason(): String = "CHASSIS_STOPPING"
}
