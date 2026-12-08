package dev.mibot.core

import dev.mibot.core.ble.*
import kotlin.test.*

/**
 * BLE_BUSY / CONTROL_SESSION_LOST reproduction and trace analysis.
 *
 * Everything here is a device-free model of the client's observable policy plus a parser for
 * captured traces. It is reproduction *evidence for a hypothesis*, never device or firmware proof.
 */
class BleSessionDiagnosticsTest {

    private val policy = BleAttPolicy()

    private fun trace(vararg lines: String) = BleTraceParser.parse(lines.joinToString("\n"))

    // ------------------------------------------------------------- mirrored policy numbers

    @Test fun modelKeepsLegacyPolicyNumbersForReplayingOldEvidence() {
        assertEquals(250L, policy.pollIntervalMs, "EspBleClient status loop delay(250)")
        assertEquals(3, policy.attExchangesPerPoll, "HEARTBEAT write + HEARTBEAT read + STATUS read")
        assertEquals(8_000L, policy.operationTimeoutMs, "EspBleProtocol.OPERATION_MS")
        assertEquals(83L, policy.perExchangeBudgetMs, "250 ms tick / 3 exchanges")
    }

    // ------------------------------------------------------------- trace parsing

    @Test fun traceParserAcceptsTheDocumentedFormatAndSkipsComments() {
        val events = trace(
            "# BLE trace v1",
            "",
            "t=0 kind=POLL",
            "t=250 kind=ATT_BEGIN detail=HEARTBEAT",
            "t=280 kind=BUSY detail=poll 1",
        )
        assertEquals(3, events.size)
        assertEquals(BleTraceKind.POLL, events[0].kind)
        assertEquals("HEARTBEAT", events[1].detail)
    }

    @Test fun traceParserRejectsMalformedOrUnboundedInput() {
        assertFailsWith<IllegalArgumentException> { trace("t=0 kind=NOT_A_KIND") }
        assertFailsWith<IllegalArgumentException> { trace("kind=POLL") }
        assertFailsWith<IllegalArgumentException> { trace("t=abc kind=POLL") }
        assertFailsWith<IllegalArgumentException> { trace("t=-5 kind=POLL") }
        assertFailsWith<IllegalArgumentException> { trace("t=100 kind=POLL", "t=50 kind=POLL") }
        assertFailsWith<IllegalArgumentException> { trace("t=0 kind=POLL " + "x".repeat(300)) }
    }

    // ------------------------------------------------------------- BLE_BUSY reproduction

    @Test fun fastAttCannotProduceBusyButSlowAttDoes() {
        val fast = BleBusyStress.withConstantLatency(attLatencyMs = 20)
        assertEquals(60L, fast.pollWorkMs)
        assertEquals(0, fast.busyRejections, "60 ms of work fits inside the 250 ms tick")
        assertNull(fast.firstBusyAtMs)

        val slow = BleBusyStress.withConstantLatency(attLatencyMs = 120)
        assertEquals(360L, slow.pollWorkMs)
        assertEquals(100, slow.busyRejections, "360 ms completes before the next alternate poll")
        assertEquals(250L, slow.firstBusyAtMs)
        assertFalse(slow.exceedsIdleWindow)
    }

    @Test fun busyReproductionIsDeterministicAndReportedAsOneBurst() {
        val first = BleBusyStress.withConstantLatency(attLatencyMs = 120)
        val second = BleBusyStress.withConstantLatency(attLatencyMs = 120)
        assertEquals(first.busyRejections, second.busyRejections)
        assertEquals(1, first.busyBursts.size, "contiguous rejections collapse into one burst")
        assertEquals(100, first.busyBursts.single().rejections)
    }

    @Test fun completedAttReleasesTheLockAtTheExactTickBoundary() {
        assertEquals(0, BleBusyStress.withConstantLatency(250, polls = 8,
            policy = BleAttPolicy(attExchangesPerPoll = 1)).busyRejections)
        assertEquals(2, BleBusyStress.withConstantLatency(251, polls = 4,
            policy = BleAttPolicy(attExchangesPerPoll = 1)).busyRejections)
    }

    @Test fun traceOrderDoesNotProveADeviceLossCause() {
        val report = BleTraceAnalyzer.analyze(trace("t=0 kind=STOP_TX", "t=10 kind=CONTROL_SESSION_LOST"))
        assertEquals(BleLossCause.UNKNOWN, report.losses.single().cause)
        assertEquals(BleLossCause.STOP_EPOCH_DRIFT, report.losses.single().hypothesis)
    }

    @Test fun latencyPastTheIdleWindowIsFlaggedSeparately() {
        val slow = BleBusyStress.withConstantLatency(attLatencyMs = 600)
        assertEquals(1_800L, slow.pollWorkMs)
        assertTrue(slow.exceedsIdleWindow, "3 x 600 ms exceeds the 1500 ms idle window")
    }

    @Test fun aSingleStalledExchangeCausesABusyTail() {
        val stalled = BleBusyStress.withStall(stallAtTick = 10, stallMs = 8_000)
        assertEquals(2_750L, stalled.firstBusyAtMs)
        assertEquals(31, stalled.busyRejections, "the 8 s stall blocks ticks until it releases")
        assertTrue(stalled.exceedsIdleWindow)
    }

    // ------------------------------------------------------------- trace analysis

    @Test fun busyBurstsAreDetectedAndExplainedWithNumbers() {
        val events = (0 until 20).map { BleTraceEvent(it * 250L, BleTraceKind.POLL) } +
            (1 until 20).map { BleTraceEvent(it * 250L, BleTraceKind.BUSY, "poll $it") }
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(19, report.busyRejections)
        assertEquals(1, report.busyBursts.size)
        assertTrue(report.hypotheses.any { it.contains("BLE_BUSY") && it.contains("83 ms") })
        assertEquals(250L, report.pollPeriodMs)
    }

    @Test fun aStopImmediatelyBeforeTheLossIsReportedAsEpochDrift() {
        val events = trace(
            "t=0 kind=POLL",
            "t=100 kind=STOP_TX detail=seq=9",
            "t=120 kind=STOP_ACK detail=ACCEPTED",
            "t=140 kind=CONTROL_SESSION_LOST",
        )
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(1, report.losses.size)
        assertEquals(BleLossCause.STOP_EPOCH_DRIFT, report.losses.single().hypothesis)
        assertTrue(report.hypotheses.any { it.contains("after STOP") })
    }

    @Test fun aLongSilentGapBeforeTheLossIsReportedAsIdleWindow() {
        val events = trace(
            "t=0 kind=POLL",
            "t=2400 kind=CONTROL_SESSION_LOST",
        )
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(BleLossCause.IDLE_WINDOW_EXCEEDED, report.losses.single().hypothesis)
        assertTrue(report.hypotheses.any { it.contains("idle window") })
    }

    @Test fun anAckMismatchBeforeTheLossIsReportedAsSessionOrOwnerChange() {
        val events = trace(
            "t=0 kind=POLL",
            "t=30 kind=HEARTBEAT_ACK detail=SEQ_MISMATCH",
            "t=60 kind=CONTROL_SESSION_LOST",
        )
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(BleLossCause.SESSION_OR_OWNER_CHANGE, report.losses.single().hypothesis)
        assertTrue(report.hypotheses.any { it.contains("ack mismatch") })
    }

    @Test fun aHealthyTraceProducesNoFindingsOrHypotheses() {
        val events = (0 until 40).flatMap {
            listOf(BleTraceEvent(it * 250L, BleTraceKind.POLL),
                BleTraceEvent(it * 250L + 80, BleTraceKind.HEARTBEAT_TX),
                BleTraceEvent(it * 250L + 160, BleTraceKind.HEARTBEAT_ACK),
                BleTraceEvent(it * 250L + 200, BleTraceKind.STATUS_READ))
        }
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(0, report.busyRejections)
        assertTrue(report.busyBursts.isEmpty())
        assertTrue(report.losses.isEmpty())
        assertTrue(report.hypotheses.isEmpty(), "a clean trace must not invent a hypothesis")
        assertEquals(250L, report.pollPeriodMs)
    }

    @Test fun anUndatedLossIsNotGivenAFabricatedCause() {
        val events = trace("t=0 kind=POLL", "t=100 kind=CONTROL_SESSION_LOST")
        val report = BleTraceAnalyzer.analyze(events, policy)
        assertEquals(BleLossCause.UNKNOWN, report.losses.single().hypothesis)
        assertTrue(report.hypotheses.isEmpty(), "no trigger found means no hypothesis")
    }
}
