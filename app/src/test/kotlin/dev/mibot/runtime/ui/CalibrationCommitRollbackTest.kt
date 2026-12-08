package dev.mibot.runtime.ui

import dev.mibot.core.link.EspGateStatus
import dev.mibot.runtime.esp.CalibrationSequenceRunner
import dev.mibot.runtime.esp.EspCalibrationOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationCommitRollbackTest {

    private fun sampleGate(
        cpr: List<Int> = listOf(110, 111, 112, 113),
        diameterMm: List<Int> = listOf(43, 43, 43, 43),
        compensationPermille: List<Int> = listOf(1000, 1000, 1000, 1000),
        calibratedMask: Int = 0xF,
    ) = EspGateStatus(
        cpr = cpr,
        diameterMm = diameterMm,
        compensationPermille = compensationPermille,
        calibratedMask = calibratedMask,
        closedLoopRequested = true,
        gateEnabled = false,
        gateLatched = false,
        qualified = calibratedMask and 0xF == 0xF,
        calibrationOnly = false,
        hil = false,
        refusal = "NONE",
    )

    @Test
    fun `B6a-23 calibration sequence runner aborts on first failed wheel`() {
        val sentWheels = mutableListOf<String>()
        var modeCalls = 0
        var refreshCalls = 0
        val outcome = runBlocking {
            CalibrationSequenceRunner.saveAll(
                cpr = listOf(100, 200, 300, 400),
                diameterMm = listOf(43, 43, 43, 43),
                compensationPermille = listOf(1000, 1000, 1000, 1000),
                asserted = true,
                closedLoop = true,
                sendWheel = { wheel, _, _, _, _ ->
                    sentWheels += wheel
                    if (wheel == "LR") EspCalibrationOutcome(ok = false, reason = "NACK")
                    else EspCalibrationOutcome(ok = true, reason = "OK")
                },
                sendMode = {
                    modeCalls++
                    EspCalibrationOutcome(ok = true, reason = "OK")
                },
                refreshGate = { refreshCalls++ },
            )
        }
        assertFalse(outcome.ok)
        assertEquals("LR:NACK", outcome.reason)
        assertEquals(listOf("LF", "LR"), sentWheels)
        assertEquals(0, modeCalls)
        assertEquals(1, refreshCalls)
    }

    @Test
    fun `B6a-23 calibration sequence runner succeeds only when every wheel and mode ack`() {
        val sentWheels = mutableListOf<String>()
        var modeCalls = 0
        var refreshCalls = 0
        val outcome = runBlocking {
            CalibrationSequenceRunner.saveAll(
                cpr = listOf(100, 200, 300, 400),
                diameterMm = listOf(44, 45, 46, 47),
                compensationPermille = listOf(1000, 1010, 990, 1005),
                asserted = true,
                closedLoop = true,
                sendWheel = { wheel, _, _, _, _ ->
                    sentWheels += wheel
                    EspCalibrationOutcome(ok = true, reason = "OK")
                },
                sendMode = {
                    modeCalls++
                    EspCalibrationOutcome(ok = true, reason = "OK")
                },
                refreshGate = { refreshCalls++ },
            )
        }
        assertTrue(outcome.ok)
        assertEquals(listOf("LF", "LR", "RF", "RR"), sentWheels)
        assertEquals(1, modeCalls)
        assertEquals(1, refreshCalls)
    }

    @Test
    fun `B6a-23 rollback baseline prefers gate snapshot and falls back to confirmed draft when gate missing`() {
        val confirmed = MotionCalibrationDraft(cpr = listOf(100, 101, 102, 103), asserted = false)
        val gate = sampleGate(cpr = listOf(110, 111, 112, 113), calibratedMask = 0xF)
        val baseline = rollbackCalibrationBaseline(gate = gate, confirmedDraft = confirmed)
        assertEquals(listOf(110, 111, 112, 113), baseline.cpr)
        assertTrue(baseline.asserted)

        val noGate = rollbackCalibrationBaseline(gate = null, confirmedDraft = confirmed)
        assertEquals(listOf(100, 101, 102, 103), noGate.cpr)
        assertFalse(noGate.asserted)
    }

    @Test
    fun `B6a-23 resetAll delegates to sendReset and refreshes gate`() {
        var resetCalls = 0
        var refreshCalls = 0
        val outcome = runBlocking {
            CalibrationSequenceRunner.resetAll(
                sendReset = {
                    resetCalls++
                    EspCalibrationOutcome(ok = true, reason = "RESET_OK")
                },
                refreshGate = { refreshCalls++ },
            )
        }
        assertTrue(outcome.ok)
        assertEquals(1, resetCalls)
        assertEquals(1, refreshCalls)
    }
}
