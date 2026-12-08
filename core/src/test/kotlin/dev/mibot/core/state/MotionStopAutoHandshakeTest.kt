package dev.mibot.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini 2026-12-01 round 3: the auto-stop condition is three-way conjunctive and deliberately
 * strict. These checks pin each refusal so a later "shortcut" cannot silently widen it: a safe
 * cause, every unproven link failing for NO_STOP_IN_SESSION only, and a ≤500 ms fresh stationary
 * STATUS with the latch explicitly false.
 */
class MotionStopAutoHandshakeTest {
    private val now = 10_000L

    private fun stationarySnapshot(boot: Long = 8, latch: Boolean? = false) =
        MotionStopFirmwareSnapshot(
            firmwareBootId = boot,
            armed = false,
            owner = "NONE",
            stopped = true,
            stationary = true,
            estopLatched = latch,
            statusElapsedMs = now - 120,
            observedAtElapsedMs = now - 120,
        )

    private fun wifiNoStop() = LinkStopGate(
        link = "WIFI", connected = true, proven = false,
        unprovenReason = MotionStopAutoStop.REASON_NO_STOP_IN_SESSION,
    )

    private fun verdict(
        cause: MotionStopLatchCause = MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT,
        lastBoot: Long? = null,
        snapshot: MotionStopFirmwareSnapshot? = stationarySnapshot(),
        links: List<LinkStopGate> = listOf(wifiNoStop()),
        at: Long = now,
    ) = MotionStopAutoStop.canAutoStopHandshake(
        cause = cause,
        lastActiveMotionBootId = lastBoot,
        snapshot = snapshot,
        links = links,
        nowElapsedMs = at,
    )

    @Test
    fun aSafeCauseWithOnlyNoStopInSessionAndAFreshStandstillMayAutoStop() {
        assertEquals(AutoStopVerdict.Allowed, verdict())
        assertEquals(AutoStopVerdict.Allowed, verdict(cause = MotionStopLatchCause.USER_STOP))
        // Both connected links may be unproven for the same reason; each still gets its own channel.
        assertEquals(AutoStopVerdict.Allowed,
            verdict(links = listOf(wifiNoStop(), wifiNoStop().copy(link = "BLE"))))
    }

    @Test
    fun aBootChangeMakesAnInterruptedLatchEligibleButTheSameBootNeverDoes() {
        val interrupted = verdict(
            cause = MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT,
            lastBoot = 7,
            snapshot = stationarySnapshot(boot = 8),
        )
        assertEquals(AutoStopVerdict.Allowed, interrupted)
        val sameBoot = verdict(
            cause = MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT,
            lastBoot = 8,
            snapshot = stationarySnapshot(boot = 8),
        )
        assertTrue(sameBoot is AutoStopVerdict.Refused)
        assertEquals("UNCONFIRMED_MOTION_SAME_BOOT", (sameBoot as AutoStopVerdict.Refused).code)
    }

    @Test
    fun anUnprovenLinkWithAnyOtherReasonBlocksTheHandshake() {
        val staleAck = listOf(wifiNoStop().copy(unprovenReason = "STOP_FROM_OTHER_SESSION"))
        val refused = verdict(links = staleAck) as AutoStopVerdict.Refused
        assertEquals("OTHER_REFUSAL", refused.code)
        assertEquals("WIFI:STOP_FROM_OTHER_SESSION", refused.detail)
    }

    @Test
    fun theFirmwareSnapshotMustBeFreshStoppedUnarmedAndStationary() {
        val stale = verdict(snapshot = stationarySnapshot().copy(statusElapsedMs = now - 501))
        assertEquals("STATUS_STALE", (stale as AutoStopVerdict.Refused).code)
        assertEquals("STATUS_STALE",
            (verdict(snapshot = stationarySnapshot().copy(statusElapsedMs = 0)) as AutoStopVerdict.Refused).code)

        assertEquals("ESTOP_LATCHED_OR_UNKNOWN",
            (verdict(snapshot = stationarySnapshot(latch = true)) as AutoStopVerdict.Refused).code)
        assertEquals("ESTOP_LATCHED_OR_UNKNOWN",
            (verdict(snapshot = stationarySnapshot(latch = null)) as AutoStopVerdict.Refused).code)

        assertEquals("ARMED",
            (verdict(snapshot = stationarySnapshot().copy(armed = true)) as AutoStopVerdict.Refused).code)
        assertEquals("NOT_STOPPED",
            (verdict(snapshot = stationarySnapshot().copy(stopped = false)) as AutoStopVerdict.Refused).code)
        assertEquals("NOT_STATIONARY",
            (verdict(snapshot = stationarySnapshot().copy(stationary = false)) as AutoStopVerdict.Refused).code)
        assertEquals("OWNER_EXTERNAL_SERIAL",
            (verdict(snapshot = stationarySnapshot().copy(owner = "SERIAL")) as AutoStopVerdict.Refused).code)
        assertEquals("OWNER_EXTERNAL_SERIAL",
            (verdict(snapshot = stationarySnapshot().copy(owner = "USB")) as AutoStopVerdict.Refused).code)
    }

    @Test
    fun missingEvidenceFailsClosed() {
        assertEquals("NO_LATCH_CAUSE", (verdict(cause = MotionStopLatchCause.NONE) as AutoStopVerdict.Refused).code)
        assertEquals("NO_CONNECTED_LINK",
            (verdict(links = listOf(wifiNoStop().copy(connected = false))) as AutoStopVerdict.Refused).code)
        assertEquals("ALREADY_PROVEN",
            (verdict(links = listOf(wifiNoStop().copy(proven = true))) as AutoStopVerdict.Refused).code)
        assertEquals("NO_FIRMWARE_STATUS",
            (verdict(snapshot = null) as AutoStopVerdict.Refused).code)
        assertEquals("NO_FIRMWARE_BOOT",
            (verdict(snapshot = stationarySnapshot(boot = 0)) as AutoStopVerdict.Refused).code)
    }
}
