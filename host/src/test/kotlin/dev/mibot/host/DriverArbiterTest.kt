package dev.mibot.host

import dev.mibot.host.protocol.HostProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DriverArbiterTest {

    private val clock = TestClock()
    private val arbiter = DriverArbiter(
        clock::now,
        holdTimeoutMs = HostProtocol.DRIVER_HOLD_TIMEOUT_MS,
        idleTimeoutMs = 5_000,
    )

    @Test
    fun `first console gets the seat and a second one is refused`() {
        assertTrue(arbiter.claim("t1", "书房 Windows") is DriverArbiter.Claim.Granted)
        val refused = arbiter.claim("t2", "手机遥控")
        assertEquals("书房 Windows", (refused as DriverArbiter.Claim.Busy).ownerLabel)
        assertTrue(arbiter.isOwner("t1"))
        assertFalse(arbiter.isOwner("t2"))
    }

    @Test
    fun `re-claiming keeps the original seat start time`() {
        arbiter.claim("t1", "A")
        clock.advance(100)
        val again = arbiter.claim("t1", "A") as DriverArbiter.Claim.Granted
        assertEquals(0, again.seat.sinceMs)
    }

    @Test
    fun `only the seat owner can hold`() {
        arbiter.claim("t1", "A")
        assertFalse(arbiter.noteHold("t2"))
        assertFalse(arbiter.held())
        assertTrue(arbiter.noteHold("t1"))
        assertTrue(arbiter.held())
    }

    @Test
    fun `a stale press is revoked but the seat survives a brief gap`() {
        arbiter.claim("t1", "A")
        arbiter.noteHold("t1")
        clock.advance(1_001)
        val revocations = arbiter.tick()
        assertEquals(1, revocations.size)
        assertEquals("HOLD_TIMEOUT", revocations.single().reason)
        assertTrue(revocations.single().holdRevoked)
        // The operator keeps the seat: a network hiccup must not hand control to another console.
        assertTrue(arbiter.isOwner("t1"))
        assertFalse(arbiter.held())
        // A renewal within the hold window is not a revocation.
        assertTrue(arbiter.noteHold("t1"))
        clock.advance(999)
        assertTrue(arbiter.tick().isEmpty())
    }

    @Test
    fun `the remote hold window is 1000 ms so one missed 300 ms renewal does not drop a press`() {
        // 2026-11-25: 600 -> 1000. A console renewing every DRIVER_RENEW_INTERVAL_MS may miss one
        // renewal without the host revoking a press the operator is still holding. This bounds how
        // long the SEAT survives silence, not how long the motor runs: the ESP lease ceiling is 250 ms.
        assertEquals(1_000L, HostProtocol.DRIVER_HOLD_TIMEOUT_MS)
        assertTrue(
            HostProtocol.DRIVER_HOLD_TIMEOUT_MS > 2 * HostProtocol.DRIVER_RENEW_INTERVAL_MS,
            "two missed renewals must still be inside the window",
        )
        arbiter.claim("t1", "A")
        arbiter.noteHold("t1")
        // Exactly one missed renewal (600 ms of silence, the old deadline) is no longer a revocation.
        clock.advance(600)
        assertTrue(arbiter.tick().isEmpty())
        assertTrue(arbiter.held())
        // The boundary itself: 1000 ms held, 1001 ms revoked.
        clock.advance(400)
        assertTrue(arbiter.tick().isEmpty(), "exactly at the window the press is still live")
        clock.advance(1)
        assertEquals(1, arbiter.tick().size)
    }

    @Test
    fun `a seat with no traffic at all is released`() {
        arbiter.claim("t1", "A")
        arbiter.noteHold("t1")
        clock.advance(5_001)
        // The stale press is revoked first, then the silent seat is given up on the next tick.
        assertTrue(arbiter.tick().any { it.reason == "HOLD_TIMEOUT" })
        val release = arbiter.tick()
        assertTrue(release.any { it.reason == "IDLE_TIMEOUT" && !it.holdRevoked })
        assertNull(arbiter.seat())
        assertFalse(arbiter.held())
    }

    @Test
    fun `a releasing owner frees the seat for someone else`() {
        arbiter.claim("t1", "A")
        assertFalse(arbiter.release("t2", "not owner"))
        assertTrue(arbiter.release("t1", "done"))
        assertTrue(arbiter.claim("t2", "B") is DriverArbiter.Claim.Granted)
    }

    @Test
    fun `a driver websocket closing gives the seat up immediately`() {
        arbiter.claim("t1", "A")
        arbiter.noteHold("t1")
        val revocation = arbiter.onSocketClosed("t1")
        assertEquals("WS_CLOSED", revocation?.reason)
        assertTrue(revocation!!.holdRevoked)
        assertNull(arbiter.seat())
        assertFalse(arbiter.held())
        // A bystander's socket closing must not touch the seat.
        arbiter.claim("t1", "A")
        assertNull(arbiter.onSocketClosed("t3"))
        assertTrue(arbiter.isOwner("t1"))
    }

    @Test
    fun `a safety stop clears the press bookkeeping without dropping the seat`() {
        arbiter.claim("t1", "A")
        arbiter.noteHold("t1")
        val revocation = arbiter.forceHoldRelease("STOP")
        assertTrue(revocation!!.holdRevoked)
        assertFalse(arbiter.held())
        assertTrue(arbiter.isOwner("t1"))
        // Idempotent when nothing was held.
        assertNull(arbiter.forceHoldRelease("STOP"))
    }

    @Test
    fun `activity from a bystander does not keep the seat alive`() {
        arbiter.claim("t1", "A")
        clock.advance(4_000)
        arbiter.noteActivity("t2")
        clock.advance(1_500)
        val revocations = arbiter.tick()
        assertTrue(revocations.any { it.reason == "IDLE_TIMEOUT" })
    }
}
