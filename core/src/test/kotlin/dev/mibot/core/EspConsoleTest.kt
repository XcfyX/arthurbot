package dev.mibot.core

import dev.mibot.core.body.*
import kotlin.test.*

/**
 * ESP console derivation rules (BATCH V3).
 *
 * Everything asserted here is pure logic: channel order, frame validation, gap handling, freshness,
 * ARM/hold gating, error explanation and the capability inventory. No device, firmware or motion
 * claim is made by any of these tests.
 */
class EspConsoleTest {

    private fun frame(atMs: Long, pwm: List<Int> = listOf(0, 0, 0, 0), counts: List<Long> = listOf(0, 0, 0, 0)) =
        EspTelemetryFrame.of(atMs, pwm, counts)

    // ---------------------------------------------------------------- channel order

    @Test fun channelOrderMatchesTheDocumentedFirmwareContract() {
        assertEquals(listOf("LF", "LR", "RF", "RR"), EspWheel.ORDER.map { it.label })
        assertEquals(listOf(0, 1, 2, 3), EspWheel.ORDER.map { it.index })
        assertEquals(EspWheel.LEFT_FRONT, EspWheel.ofIndex(0))
        assertEquals(EspWheel.LEFT_REAR, EspWheel.ofIndex(1))
        assertEquals(EspWheel.RIGHT_FRONT, EspWheel.ofIndex(2))
        assertEquals(EspWheel.RIGHT_REAR, EspWheel.ofIndex(3))
        assertNull(EspWheel.ofIndex(4))
        assertNull(EspWheel.ofIndex(-1))
        // LF+LR are the left side, RF+RR the right side — docs/HARDWARE.md.
        assertEquals(listOf("左", "左", "右", "右"), EspWheel.ORDER.map { it.side })
        assertEquals(4, EspWheel.CHANNEL_COUNT)
    }

    // ---------------------------------------------------------------- frame validation

    @Test fun malformedObservationsAreRejectedInsteadOfGuessed() {
        assertNull(EspTelemetryFrame.of(0, listOf(0, 0, 0, 0), listOf(0, 0, 0, 0L)), "non-positive timestamp")
        assertNull(EspTelemetryFrame.of(10, listOf(0, 0, 0), listOf(0, 0, 0)), "short arrays")
        assertNull(EspTelemetryFrame.of(10, listOf(0, 0, 0, 0, 0), listOf(0, 0, 0, 0, 0)), "long arrays")
        assertNull(EspTelemetryFrame.of(10, listOf(0, 0, 0, 256), listOf(0, 0, 0, 0)), "pwm above limit")
        assertNull(EspTelemetryFrame.of(10, listOf(0, 0, 0, -256), listOf(0, 0, 0, 0)), "pwm below limit")
        assertNotNull(EspTelemetryFrame.of(10, listOf(-255, 0, 0, 255), listOf(0, 0, 0, 0)), "boundary is valid")
    }

    // ---------------------------------------------------------------- trend history

    @Test fun historyRecordsValidFramesAndMarksEverythingElseAsGap() {
        val history = EspTrendHistory(capacityPerWheel = 8)
        assertTrue(history.push(frame(100), 100))
        assertFalse(history.push(null, 200), "missing telemetry is a gap")
        assertFalse(history.push(EspTelemetryFrame(300, listOf(0), listOf(0)), 300), "invalid frame is a gap")
        assertEquals(3, history.size)
        assertEquals(1, history.knownFrames)
        assertEquals(2, history.gaps)
        assertEquals(listOf<Int?>(0, null, null), history.pwm(EspWheel.LEFT_FRONT))
    }

    @Test fun historyRejectsNonMonotonicTimestamps() {
        val history = EspTrendHistory(capacityPerWheel = 8)
        assertTrue(history.push(frame(500), 500))
        assertFalse(history.push(frame(500), 500), "duplicate timestamp")
        assertFalse(history.push(frame(400), 400), "clock went backwards")
        assertFalse(history.push(frame(999), 0), "non-positive timestamp")
        assertEquals(1, history.size)
        assertEquals(listOf(500L), history.times())
    }

    @Test fun historyStaysBoundedAndKeepsTheNewestWindow() {
        val history = EspTrendHistory(capacityPerWheel = 10)
        for (t in 1..100) history.push(frame(t.toLong(), pwm = listOf(t, 0, 0, 0), counts = listOf(t.toLong(), 0, 0, 0)), t.toLong())
        assertEquals(10, history.size)
        assertEquals((91L..100L).toList(), history.times())
        assertEquals(100, history.latest(EspWheel.LEFT_FRONT))
        assertEquals(100L, history.latestCounts(EspWheel.LEFT_FRONT))
    }

    @Test fun allSeriesStayAlignedWithTheTimeline() {
        val history = EspTrendHistory(capacityPerWheel = 12)
        history.push(frame(100, counts = listOf(1, 1, 1, 1)), 100)
        history.push(null, 150)
        history.push(frame(200, counts = listOf(2, 2, 2, 2)), 200)
        for (wheel in EspWheel.ORDER) {
            assertEquals(history.size, history.pwm(wheel).size, "pwm series ${wheel.label}")
            assertEquals(history.size, history.counts(wheel).size, "counts series ${wheel.label}")
            assertEquals(history.size, history.delta(wheel).size, "delta series ${wheel.label}")
        }
    }

    @Test fun deltaIsNullAtTheStartAndAcrossGapsOrOutages() {
        val history = EspTrendHistory(capacityPerWheel = 8, maxGapMs = 2_000)
        history.push(frame(1_000, counts = listOf(10, 0, 0, 0)), 1_000)
        history.push(null, 1_100)                                              // gap
        history.push(frame(1_200, counts = listOf(11, 0, 0, 0)), 1_200)
        history.push(frame(2_400, counts = listOf(12, 0, 0, 0)), 2_400)        // 1200 ms apart -> measurable
        history.push(frame(5_000, counts = listOf(13, 0, 0, 0)), 5_000)        // 2600 ms apart -> not measurable
        assertEquals(listOf(null, null, null, 1L, null), history.delta(EspWheel.LEFT_FRONT))
    }

    @Test fun historyReportsLatestPerWheelIndependently() {
        val history = EspTrendHistory(capacityPerWheel = 8)
        history.push(frame(100, pwm = listOf(10, -10, 0, 0), counts = listOf(1, 2, 3, 4)), 100)
        assertEquals(10, history.latest(EspWheel.LEFT_FRONT))
        assertEquals(-10, history.latest(EspWheel.LEFT_REAR))
        assertEquals(0, history.latest(EspWheel.RIGHT_FRONT))
        assertEquals(4L, history.latestCounts(EspWheel.RIGHT_REAR))
    }

    @Test fun historyRejectsInvalidCapacityAndCanBeCleared() {
        assertFailsWith<IllegalArgumentException> { EspTrendHistory(capacityPerWheel = 1) }
        assertFailsWith<IllegalArgumentException> { EspTrendHistory(capacityPerWheel = 0) }
        assertFailsWith<IllegalArgumentException> { EspTrendHistory(capacityPerWheel = 4097) }
        val history = EspTrendHistory(capacityPerWheel = 4)
        history.push(frame(100), 100)
        history.clear()
        assertEquals(0, history.size)
        assertTrue(history.times().isEmpty())
    }

    // ---------------------------------------------------------------- freshness

    @Test fun freshnessFollowsTheSharedLinkPolicy() {
        assertEquals(EspFreshness.UNKNOWN, EspConsoleRules.freshness(0, 10_000))
        assertEquals(EspFreshness.UNKNOWN, EspConsoleRules.freshness(9_000, 8_000), "now before receive time")
        assertEquals(EspFreshness.FRESH, EspConsoleRules.freshness(10_000, 10_000))
        assertEquals(EspFreshness.FRESH, EspConsoleRules.freshness(10_000, 12_000), "exactly at the limit")
        assertEquals(EspFreshness.STALE, EspConsoleRules.freshness(10_000, 12_001))
        assertEquals(EspLinkPolicy.TELEMETRY_MS, 2_000L, "console must use the client's freshness limit")
    }

    // ---------------------------------------------------------------- sampler policy

    @Test fun samplerAppendsAFrameOnlyForANewObservation() {
        assertEquals(EspSampleDecision.Frame(1_000L), EspFrameSampler.decide(1_000, 0, 0, 1_000))
        assertEquals(EspSampleDecision.Frame(2_000L), EspFrameSampler.decide(2_000, 1_000, 1_000, 2_000))
        // Same observation polled again: polling must not fabricate a sample.
        assertEquals(EspSampleDecision.Idle, EspFrameSampler.decide(2_000, 2_000, 2_000, 2_400))
        assertEquals(EspSampleDecision.Idle, EspFrameSampler.decide(2_000, 2_000, 2_000, 3_900))
    }

    @Test fun samplerAppendsAGapOnlyAfterTheStreamGoesStale() {
        assertEquals(EspSampleDecision.Gap(4_100L), EspFrameSampler.decide(2_000, 2_000, 2_000, 4_100))
        // No telemetry has ever arrived: an all-unknown console must stay empty, not grow gaps.
        assertEquals(EspSampleDecision.Idle, EspFrameSampler.decide(0, 0, 0, 99_999))
    }

    @Test fun samplerTimestampsFramesWithTheReceiveTimeNotThePollTime() {
        assertEquals(EspSampleDecision.Frame(1_000L), EspFrameSampler.decide(1_000, 0, 0, 1_234))
    }

    // ---------------------------------------------------------------- motion gates

    @Test fun armGateRequiresEveryConditionAndNamesTheBlocker() {
        assertTrue(EspConsoleRules.armAllowed("CONNECTED", true, false, "WIFI", 9_500, 10_000))
        assertFalse(EspConsoleRules.armAllowed("RECONNECTING", true, false, "WIFI", 9_500, 10_000))
        assertFalse(EspConsoleRules.armAllowed("CONNECTED", false, false, "WIFI", 9_500, 10_000))
        assertFalse(EspConsoleRules.armAllowed("CONNECTED", true, true, "WIFI", 9_500, 10_000))
        assertFalse(EspConsoleRules.armAllowed("CONNECTED", true, false, "NONE", 9_500, 10_000))
        assertFalse(EspConsoleRules.armAllowed("CONNECTED", true, false, "WIFI", 1_000, 10_000), "stale telemetry")
        val blockers = EspConsoleRules.armBlockers("DISCONNECTED", false, true, "NONE", 0, 10_000)
        assertEquals(5, blockers.size)
        assertTrue(blockers.any { it.contains("WIFI") })
        assertTrue(blockers.any { it.contains("遥测") })
    }

    @Test fun holdRequiresTheArmPermit() {
        assertTrue(EspConsoleRules.holdBlockers(true, true, 60).isEmpty())
        assertTrue(EspConsoleRules.holdBlockers(false, true, 60).any { it.contains("ARM") })
        assertTrue(EspConsoleRules.holdBlockers(true, false, 60).any { it.contains("armed") })
        assertTrue(EspConsoleRules.holdBlockers(true, true, 0).any { it.contains("幅值") })
    }

    @Test fun errorCodesAreExplainedIncludingCompoundDriveRejection() {
        assertEquals("无连接错误", EspConsoleRules.explainError(""))
        assertTrue(EspConsoleRules.explainError("DRIVE_REJECTED:LEASE").contains("已立即 STOP"))
        assertTrue(EspConsoleRules.explainError("DRIVE_REJECTED").contains("已立即 STOP"))
        assertTrue(EspConsoleRules.explainError("BOOT_CHANGED").contains("重启"))
        assertTrue(EspConsoleRules.explainError("SESSION_HTTP_404").contains("/session"))
        assertTrue(EspConsoleRules.explainError("WEIRD_NEW_CODE").contains("WEIRD_NEW_CODE"))
    }

    // ---------------------------------------------------------------- capability inventory

    @Test fun capabilityMatrixSeparatesLiveDataFromUnverifiedHardware() {
        val available = EspCapabilityMatrix.byLevel(EspSupportLevel.AVAILABLE)
        assertTrue(available.any { it.name.contains("PWM") })
        assertTrue(available.any { it.name.contains("编码器计数") })
        assertTrue(available.any { it.name.contains("映射") })
        // CPR and polarity are never advertised as available: they were never measured to repeatability.
        assertTrue(available.none { it.name.contains("CPR") })
        assertTrue(available.none { it.name.contains("极性") })
        assertTrue(EspCapabilityMatrix.byLevel(EspSupportLevel.UNCALIBRATED).any { it.name.contains("CPR") })
        assertTrue(EspCapabilityMatrix.byLevel(EspSupportLevel.UNCALIBRATED).any { it.name.contains("极性") })
        assertTrue(EspCapabilityMatrix.byLevel(EspSupportLevel.NOT_IN_TELEMETRY).any { it.name.contains("每轮故障") })
        assertTrue(EspCapabilityMatrix.byLevel(EspSupportLevel.NOT_PARSED).any { it.name.contains("有效性") })
        assertTrue(EspCapabilityMatrix.byLevel(EspSupportLevel.DEVICE_REQUIRED).any { it.name.contains("停稳") })
        assertTrue(EspCapabilityMatrix.entries.all { it.note.isNotBlank() })
        assertTrue(EspCapabilityMatrix.entries.all { it.name.isNotBlank() })
    }

    // ---------------------------------------------------------------- console view

    @Test fun freshTelemetryProducesKnownPerWheelValues() {
        val history = EspTrendHistory(capacityPerWheel = 16)
        history.push(frame(9_800, pwm = listOf(60, -60, 0, 0), counts = listOf(1_000, -1_000, 5, 6)), 9_800)
        history.push(frame(9_900, pwm = listOf(70, -70, 0, 0), counts = listOf(1_020, -1_020, 5, 6)), 9_900)
        val view = EspConsoleModel.build("CONNECTED", 9_900, 10_000, history, fault = false,
            watchdogExpired = false, owner = "WIFI", armed = false, enabled = true, motionPermit = false)
        assertEquals(EspFreshness.FRESH, view.freshness)
        val lf = view.wheelByIndex.getValue(EspWheel.LEFT_FRONT)
        assertEquals(70, lf.pwm)
        assertEquals(1_020L, lf.counts)
        assertEquals(20L, lf.delta)
        assertEquals(EspValueState.KNOWN, lf.pwmState)
        assertTrue(lf.active)
        assertEquals(2, view.knownFrames)
    }

    @Test fun staleTelemetryNeverRendersAValue() {
        val history = EspTrendHistory(capacityPerWheel = 16)
        history.push(frame(1_000, pwm = listOf(60, 0, 0, 0), counts = listOf(1_000, 0, 0, 0)), 1_000)
        val view = EspConsoleModel.build("CONNECTED", 1_000, 10_000, history, fault = false,
            watchdogExpired = false, owner = "WIFI", armed = true, enabled = true, motionPermit = false)
        assertEquals(EspFreshness.STALE, view.freshness)
        for (wheel in EspWheel.ORDER) {
            assertNull(view.wheelByIndex.getValue(wheel).pwm, "stale ${wheel.label} pwm must be unknown")
            assertNull(view.wheelByIndex.getValue(wheel).counts, "stale ${wheel.label} counts must be unknown")
            assertEquals(EspValueState.UNKNOWN, view.wheelByIndex.getValue(wheel).pwmState)
        }
        // The history itself is retained for the trend, only the live reading is withheld.
        assertEquals(listOf<Int?>(60), view.wheelByIndex.getValue(EspWheel.LEFT_FRONT).pwmTrend)
        assertTrue(view.anomalies.any { it.contains("遥测过期") })
    }

    @Test fun unknownTelemetryIsLabelledUnknownRatherThanZero() {
        val view = EspConsoleModel.build("DISCONNECTED", 0, 10_000, EspTrendHistory(), fault = false,
            watchdogExpired = false, owner = "UNKNOWN", armed = false, enabled = false, motionPermit = false)
        assertEquals(EspFreshness.UNKNOWN, view.freshness)
        assertTrue(view.anomalies.any { it.contains("遥测未知") })
        assertTrue(view.wheels.all { it.pwm == null && it.counts == null })
        assertFalse(view.anomalies.any { it.contains("Owner") }, "UNKNOWN owner is not an anomaly")
    }

    @Test fun consoleAnomaliesReflectEspFlags() {
        val history = EspTrendHistory(capacityPerWheel = 4)
        history.push(frame(9_900), 9_900)
        val view = EspConsoleModel.build("CONNECTED", 9_900, 10_000, history, fault = true,
            watchdogExpired = true, owner = "NONE", armed = false, enabled = true, motionPermit = true,
            stopAck = "TIMEOUT_UNKNOWN")
        assertTrue(view.anomalies.any { it.contains("fault") })
        assertTrue(view.anomalies.any { it.contains("watchdog") })
        assertTrue(view.anomalies.any { it.contains("Owner=NONE") })
        assertTrue(view.anomalies.any { it.contains("未 ARM") })
        assertTrue(view.anomalies.any { it.contains("运动许可") })
        assertTrue(view.anomalies.any { it.contains("STOP") })
    }

    // ---------------------------------------------------------------- session isolation

    @Test fun identityChangeCutsTheHistorySoDeltasNeverSpanSessions() {
        val history = EspTrendHistory(capacityPerWheel = 16)
        val first = EspLinkIdentity(boot = 7, session = 100, connection = "CONNECTED")
        assertFalse(history.cutIfIdentityChanged(first), "the first identity has nothing to cut")
        history.push(frame(1_000, counts = listOf(0, 0, 0, 0)), 1_000)
        history.push(frame(1_100, counts = listOf(5, 0, 0, 0)), 1_100)
        assertEquals(5L, history.delta(EspWheel.LEFT_FRONT).last())

        // The ESP rebooted: every earlier sample describes a different controller run.
        val second = EspLinkIdentity(boot = 8, session = 100, connection = "CONNECTED")
        assertTrue(history.cutIfIdentityChanged(second))
        assertEquals(0, history.size)
        assertTrue(history.delta(EspWheel.LEFT_FRONT).isEmpty(), "a cut leaves nothing to difference")

        history.push(frame(1_200, counts = listOf(900, 0, 0, 0)), 1_200)
        assertNull(history.delta(EspWheel.LEFT_FRONT).last(), "no delta may be computed across sessions")
    }

    @Test fun aNewSessionOrAReconnectionAlsoCuts() {
        val history = EspTrendHistory(capacityPerWheel = 8)
        history.cutIfIdentityChanged(EspLinkIdentity(7, 100, "CONNECTED"))
        history.push(frame(1_000, counts = listOf(1, 0, 0, 0)), 1_000)

        assertTrue(history.cutIfIdentityChanged(EspLinkIdentity(7, 101, "CONNECTED")), "new session")
        assertEquals(0, history.size)

        history.push(frame(1_100, counts = listOf(2, 0, 0, 0)), 1_100)
        assertTrue(history.cutIfIdentityChanged(EspLinkIdentity(7, 101, "RECONNECTING")), "link lost")
        assertEquals(0, history.size)

        history.push(frame(1_200, counts = listOf(3, 0, 0, 0)), 1_200)
        assertTrue(history.cutIfIdentityChanged(EspLinkIdentity(7, 101, "CONNECTED")), "re-established")
        assertEquals(0, history.size)
    }

    @Test fun anUnchangedIdentityNeverCuts() {
        val history = EspTrendHistory(capacityPerWheel = 8)
        val identity = EspLinkIdentity(7, 100, "CONNECTED")
        history.cutIfIdentityChanged(identity)
        history.push(frame(1_000, counts = listOf(1, 0, 0, 0)), 1_000)
        repeat(5) { assertFalse(history.cutIfIdentityChanged(identity)) }
        assertEquals(1, history.size)
        assertTrue(identity.usable)
        assertFalse(EspLinkIdentity(0, 0, "DISCONNECTED").usable)
        assertFalse(EspLinkIdentity(7, 100, "RECONNECTING").usable)
    }

    // ---------------------------------------------------------------- manual gate

    @Test fun manualGateRequiresEveryConnectionCondition() {
        fun gate(
            connection: String = "CONNECTED", enabled: Boolean = true, fault: Boolean = false,
            owner: String = "WIFI", receivedAt: Long = 9_500, permit: Boolean = true, armed: Boolean = true,
            magnitude: Int = 60, now: Long = 10_000,
        ) = EspConsoleRules.manualGate(connection, enabled, fault, owner, receivedAt, permit, armed, magnitude, now)

        assertTrue(gate().armEnabled)
        assertTrue(gate().holdEnabled)
        assertFalse(gate(connection = "RECONNECTING").armEnabled)
        assertFalse(gate(enabled = false).armEnabled)
        assertFalse(gate(fault = true).armEnabled)
        assertFalse(gate(owner = "NONE").armEnabled)
        assertFalse(gate(receivedAt = 1_000).armEnabled, "stale telemetry must block the buttons")
        // ARM may be available while a hold still is not.
        assertTrue(gate(permit = false).armEnabled)
        assertFalse(gate(permit = false).holdEnabled)
        assertFalse(gate(armed = false).holdEnabled)
        assertFalse(gate(magnitude = 0).holdEnabled)
        // Every blocker is named so the operator can see why a pad is dead.
        assertTrue(gate(fault = true).holdReason.isNotBlank())
        assertTrue(gate(receivedAt = 1_000).holdReason.contains("遥测"))
        assertTrue(gate(permit = false).holdReason.contains("ARM"))
    }

    // ---------------------------------------------------------------- arm freshness vs display freshness

    @Test fun armGateUsesTheTransportWindowNotTheDisplayWindow() {
        // The display keeps a value on screen for 2 s, but EspWifiClient refuses ARM and every DRIVE
        // once the sample is older than 500 ms. The gate must follow the transport, not the display.
        assertEquals(500L, EspConsoleRules.ARM_FRESHNESS_MS, "mirrors `elapsed !in 0..500` in EspWifiClient")
        assertEquals(EspFreshness.FRESH, EspConsoleRules.freshness(9_500, 10_000), "display window is 2000 ms")
        assertEquals(EspFreshness.FRESH, EspConsoleRules.commandFreshness(9_500, 10_000), "500 ms is still inside")
        assertEquals(EspFreshness.STALE, EspConsoleRules.commandFreshness(9_499, 10_000), "501 ms is outside")
        assertTrue(EspConsoleRules.armAllowed("CONNECTED", true, false, "WIFI", 9_600, 10_000), "400 ms is inside the window")
        assertFalse(EspConsoleRules.armAllowed("CONNECTED", true, false, "WIFI", 9_499, 10_000), "501 ms is outside the window")
        // The boundary is inclusive, matching the client's `0..500`.
        assertTrue(EspConsoleRules.armAllowed("CONNECTED", true, false, "WIFI", 9_500, 10_000))
        val blocker = EspConsoleRules.armBlockers("CONNECTED", true, false, "WIFI", 9_499, 10_000).single()
        assertTrue(blocker.contains("500"), "the blocker must name the real window: $blocker")
    }
}
