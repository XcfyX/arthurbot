package dev.mibot.host

import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.TelemetryFrame
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B5e-04: releasing a seat must also fence the chassis hold.
 *
 * The fence is what a new console sees between "seat is free" and "the old press is physically over".
 */
class ChassisReleaseFenceTest {
    private val clock = TestClock(1_000_000)
    private val fence = ChassisReleaseFence(clock::now, leaseCeilingMs = 300L)

    private fun frame(
        connection: String = "CONNECTED",
        fresh: Boolean = true,
        owner: String? = "NONE",
        stopConfirmed: Boolean = true,
    ): TelemetryFrame {
        val unknown = TelemetryFrame.unknown(clock.now(), DriverTelemetry(false, null, null, 0, 120, 600, 300))
        return unknown.copy(
            esp = unknown.esp.copy(connection = connection, fresh = fresh, owner = owner),
            safety = unknown.safety.copy(stopConfirmed = stopConfirmed),
        )
    }

    @Test
    fun aNewClaimIsRefusedUntilTheOldPressIsProvenStopped() {
        fence.onSeatReleased()
        assertFalse(fence.canClaim(), "the seat release alone must not admit a new press")
        clock.advance(299)
        assertFalse(fence.canClaim())
        clock.advance(2)
        assertTrue(fence.canClaim(), "the firmware lease ceiling proves standstill")
    }

    @Test
    fun freshFirmwareTelemetrySayingNoOwnerClearsTheFenceEarly() {
        fence.onSeatReleased()
        fence.observe(frame(owner = "NONE"))
        assertTrue(fence.canClaim())
    }

    @Test
    fun unknownOrStaleTelemetryDoesNotClaimStandstill() {
        fence.onSeatReleased()
        fence.observe(frame(fresh = false, owner = null, stopConfirmed = false))
        fence.observe(frame(fresh = true, owner = null, stopConfirmed = false))
        assertFalse(fence.canClaim())
        // Still bounded: an unparseable telemetry stream may not strand the seat.
        clock.advance(301)
        assertTrue(fence.canClaim())
    }

    @Test
    fun aDisconnectedEspLinkCannotHoldAMotor() {
        fence.onSeatReleased()
        fence.observe(frame(connection = "DISCONNECTED", fresh = false, owner = null, stopConfirmed = false))
        assertTrue(fence.canClaim())
    }

    @Test
    fun freshNonNullPwmKeepsTheSeatClosedBeyondTheLeaseCeiling() {
        fence.onSeatReleased()
        val unknown = TelemetryFrame.unknown(clock.now(), DriverTelemetry(false, null, null, 0, 120, 600, 300))
        fence.observe(unknown.copy(
            esp = unknown.esp.copy(connection = "CONNECTED", fresh = true, owner = "WIFI",
                pwm = listOf(60, 60, 60, 60)),
        ))
        clock.advance(301)
        assertFalse(fence.canClaim(), "telemetry still reports wheel output; the lease bound is not proof")
        clock.advance(800) // the sample is now stale, so the firmware lease bounds the motor again
        assertTrue(fence.canClaim())
    }
}
