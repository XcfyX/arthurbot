package dev.mibot.core

import dev.mibot.core.link.EspLinkProtocol
import dev.mibot.core.link.LinkId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The wire grammar must match `Controller::executeWifi` exactly, because BLE and Wi-Fi share it and
 * a mismatch would either be rejected by the ESP or, worse, be accepted with different semantics.
 */
class EspLinkProtocolTest {

    @Test fun motionCarriesLeaseThenAbsoluteExpiryInFirmwareOrder() {
        val built = EspLinkProtocol.drive(7, 1, 3, 60, 60, ttlMs = 200, expiryAbsMs = 120_000)
        val text = (built as EspLinkProtocol.Build.Ok).text
        assertEquals("W1 7 1 3 DRIVE 60 60 200 120000", text)
        assertEquals(9, text.split(' ').size, "motion frames carry two trailing numbers")
    }

    @Test fun nonMotionCommandsAreExactlyFiveTokens() {
        assertEquals("W1 7 1 1 HELLO", (EspLinkProtocol.hello(7, 1, 1) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 7 1 2 ARM", (EspLinkProtocol.arm(7, 1, 2) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 7 1 3 STOP", (EspLinkProtocol.stop(7, 1, 3) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 7 1 4 RELEASE", (EspLinkProtocol.release(7, 1, 4) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 7 1 5 HEARTBEAT", (EspLinkProtocol.heartbeat(7, 1, 5) as EspLinkProtocol.Build.Ok).text)
        // The firmware requires exactly five tokens for STOP; anything else is MALFORMED.
        assertEquals(5, (EspLinkProtocol.stop(7, 1, 3) as EspLinkProtocol.Build.Ok).text.split(' ').size)
    }

    @Test fun estopLatchesAndClearStopIsTheOnlyRelease() {
        assertEquals("W1 7 1 6 ESTOP", (EspLinkProtocol.estop(7, 1, 6) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 7 1 7 CLEARSTOP", (EspLinkProtocol.clearStop(7, 1, 7) as EspLinkProtocol.Build.Ok).text)
        assertEquals(5, (EspLinkProtocol.estop(7, 1, 6) as EspLinkProtocol.Build.Ok).text.split(' ').size)
        assertTrue(EspLinkProtocol.Op.ESTOP.bleSupported && !EspLinkProtocol.Op.ESTOP.motion)
        assertTrue(EspLinkProtocol.Op.CLEARSTOP.bleSupported && !EspLinkProtocol.Op.CLEARSTOP.motion)
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.estop(0, 1, 6) as EspLinkProtocol.Build.Refused).reason)
    }

    @Test fun transportRefusesLeaseOutsideItsOwnWindow() {
        // executeWifi rejects remaining<50 || remaining>250 for the lease token.
        assertEquals(EspLinkProtocol.Reject.LEASE,
            (EspLinkProtocol.drive(1, 1, 1, 10, 10, ttlMs = 40, expiryAbsMs = 1_000) as EspLinkProtocol.Build.Refused).reason)
        assertEquals(EspLinkProtocol.Reject.LEASE,
            (EspLinkProtocol.drive(1, 1, 1, 10, 10, ttlMs = 251, expiryAbsMs = 1_000) as EspLinkProtocol.Build.Refused).reason)
        assertTrue(EspLinkProtocol.drive(1, 1, 1, 10, 10, ttlMs = 50, expiryAbsMs = 1_000) is EspLinkProtocol.Build.Ok)
        assertTrue(EspLinkProtocol.drive(1, 1, 1, 10, 10, ttlMs = 250, expiryAbsMs = 1_000) is EspLinkProtocol.Build.Ok)
    }

    @Test fun bothTransportsAcceptFullEightBitPwmAndRejectOverflow() {
        for (magnitude in listOf(1, 60, 120, 254, 255)) {
            assertTrue(EspLinkProtocol.drive(1, 1, magnitude.toLong(), magnitude, -magnitude,
                ttlMs = 200, expiryAbsMs = 5_000, pwmMagnitude = EspLinkProtocol.PWM_LIMIT) is EspLinkProtocol.Build.Ok)
        }
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.drive(1, 1, 1, 256, 0, 200, 5_000,
                pwmMagnitude = EspLinkProtocol.PWM_LIMIT) as EspLinkProtocol.Build.Refused).reason)
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.wheel(1, 1, 1, "LF", -256, 200, 5_000,
                pwmMagnitude = EspLinkProtocol.PWM_LIMIT) as EspLinkProtocol.Build.Refused).reason)
    }

    @Test fun singleWheelValidatesTheWheelName() {
        assertTrue(EspLinkProtocol.wheel(1, 1, 1, "LF", 40, 200, 5_000) is EspLinkProtocol.Build.Ok)
        assertEquals("W1 1 1 1 WHEEL RF -30 200 5000",
            (EspLinkProtocol.wheel(1, 1, 1, "RF", -30, 200, 5_000) as EspLinkProtocol.Build.Ok).text)
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.wheel(1, 1, 1, "XX", 10, 200, 5_000) as EspLinkProtocol.Build.Refused).reason)
    }

    @Test fun closedLoopSpeedIsAvailableOnBothTransports() {
        // Owner decision 2026-10-14: the transport is no longer a gate. The hardware qualification is
        // reported by the ESP reply, never assumed by the codec.
        assertEquals("W1 1 1 1 SPEED 100 -100 200 5000",
            (EspLinkProtocol.speed(1, 1, 1, 100, -100, 200, 5_000) as EspLinkProtocol.Build.Ok).text)
        assertEquals("W1 1 1 2 SPEEDWHEEL RR 300 200 5000",
            (EspLinkProtocol.speedWheel(1, 1, 2, "RR", 300, 200, 5_000) as EspLinkProtocol.Build.Ok).text)
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.speed(1, 1, 1, 9000, 0, 200, 5_000) as EspLinkProtocol.Build.Refused).reason)
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.speedWheel(1, 1, 1, "XX", 10, 200, 5_000) as EspLinkProtocol.Build.Refused).reason)
    }

    @Test fun handoverIsAnExplicitCommandWithANonRegressingEpoch() {
        assertEquals("W1 7 3 9 TAKEOVER", (EspLinkProtocol.takeover(7, 3, 9) as EspLinkProtocol.Build.Ok).text)
        assertEquals(3L, EspLinkProtocol.takeoverEpoch(telemetryEpoch = 3, localEpoch = 1))
        assertEquals(5L, EspLinkProtocol.takeoverEpoch(telemetryEpoch = 3, localEpoch = 5), "a local epoch may lead")
        assertEquals(1L, EspLinkProtocol.takeoverEpoch(telemetryEpoch = null, localEpoch = 1))
        assertTrue(EspLinkProtocol.Op.TAKEOVER.bleSupported && !EspLinkProtocol.Op.TAKEOVER.motion)
    }

    @Test fun expiryWindowMatchesTheFirmwareCheck() {
        assertTrue(EspLinkProtocol.expiryWithinWindow(5_050, 5_000))
        assertTrue(EspLinkProtocol.expiryWithinWindow(5_250, 5_000))
        assertFalse(EspLinkProtocol.expiryWithinWindow(5_049, 5_000), "expiry too close")
        assertFalse(EspLinkProtocol.expiryWithinWindow(5_251, 5_000), "expiry too far")
        assertFalse(EspLinkProtocol.expiryWithinWindow(4_000, 5_000), "expiry already past")
    }

    @Test fun replyParsingMatchesTheFirmwareGrammar() {
        val ok = assertNotNull(EspLinkProtocol.parseReply("W1 7 1 3 OK DRIVE 60 60 1"))
        assertTrue(ok.ok); assertEquals(7L, ok.session); assertEquals(3L, ok.seq)
        assertEquals(60, ok.left); assertEquals(60, ok.right); assertEquals(true, ok.enabled)
        val err = assertNotNull(EspLinkProtocol.parseReply("M1 9 1 4 ERR OWNER_BUSY"))
        assertFalse(err.ok); assertEquals("OWNER_BUSY", err.reason)
        assertNull(err.left)
        assertNull(EspLinkProtocol.parseReply("garbage"))
        assertNull(EspLinkProtocol.parseReply("W1 7 1 3 MAYBE DRIVE"))
        assertNull(EspLinkProtocol.parseReply("W1 7 1"))
    }

    @Test fun aRealisticCommandFitsTheRequiredMtuAndALongOneDoesNot() {
        val typical = (EspLinkProtocol.drive(7, 1, 3, 60, 60, 200, 120_000) as EspLinkProtocol.Build.Ok).text
        assertTrue(EspLinkProtocol.fitsMtu(typical, mtu = 247), "a negotiated Mi9 MTU carries a command")
        assertTrue(EspLinkProtocol.fitsMtu(typical, mtu = EspLinkProtocol.MIN_COMMAND_MTU),
            "the declared minimum MTU must actually carry a command")
        val longest = (EspLinkProtocol.drive(2_147_483_647L, 2_147_483_647L, 2_147_483_647L,
            -255, -255, 250, 4_294_967_295L) as EspLinkProtocol.Build.Ok).text
        assertTrue(EspLinkProtocol.fitsMtu(longest, mtu = EspLinkProtocol.MIN_COMMAND_MTU),
            "MIN_COMMAND_MTU must cover the longest form the codec can emit")
        assertFalse(EspLinkProtocol.fitsMtu(longest, mtu = 23),
            "the 23-byte default MTU cannot carry a control frame, so the client must negotiate")
    }

    @Test fun theCodecNeverEmitsAnUnescapedOrEmptyField() {
        val built = EspLinkProtocol.drive(1, 1, 1, 0, 0, 200, 9_000) as EspLinkProtocol.Build.Ok
        assertTrue(built.text.split(' ').none { it.isEmpty() })
        assertEquals(EspLinkProtocol.Reject.RANGE,
            (EspLinkProtocol.drive(0, 1, 1, 10, 10, 200, 9_000) as EspLinkProtocol.Build.Refused).reason,
            "a session id must be positive")
    }
}
