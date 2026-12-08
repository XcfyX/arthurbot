package dev.mibot.core

import dev.mibot.core.link.EspGateStatus
import dev.mibot.core.link.EspLinkProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The count-gate frames and the gate snapshot the main-line firmware actually emits.
 *
 * Nothing here moves a wheel: `CALWHEEL`/`CALMODE`/`CALRESET` only store a record, and
 * `GATEOPEN`/`GATECLOSE` only move the runtime switch the board qualifies itself. The tests pin the
 * wire shape (arity is what `Safety.h` validates) and pin that a non-gate JSON object can never be
 * read as gate state.
 */
class EspGateProtocolTest {

    private val session = 7L
    private val epoch = 3L
    private val seq = 42L

    private fun text(build: EspLinkProtocol.Build): String =
        (build as EspLinkProtocol.Build.Ok).text

    @Test fun gateReadIsFiveTokensLikeTheOtherReads() {
        assertEquals("W1 7 3 42 GATESTATUS", text(EspLinkProtocol.gateStatus(session, epoch, seq)))
    }

    @Test fun gateSwitchFramesCarryNoArguments() {
        assertEquals("W1 7 3 42 GATEOPEN", text(EspLinkProtocol.gateOpen(session, epoch, seq)))
        assertEquals("W1 7 3 42 GATECLOSE", text(EspLinkProtocol.gateClose(session, epoch, seq)))
        assertEquals("W1 7 3 42 CALRESET", text(EspLinkProtocol.resetCalibration(session, epoch, seq)))
    }

    @Test fun calibrationModeIsASixTokenFrame() {
        assertEquals("W1 7 3 42 CALMODE 1", text(EspLinkProtocol.calibrationMode(session, epoch, seq, true)))
        assertEquals("W1 7 3 42 CALMODE 0", text(EspLinkProtocol.calibrationMode(session, epoch, seq, false)))
    }

    @Test fun wheelCalibrationIsATenTokenFrameWithAssertionFlag() {
        assertEquals("W1 7 3 42 CALWHEEL LF 2800 43 1000 1",
            text(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 2800, 43, 1000, true)))
        assertEquals("W1 7 3 42 CALWHEEL RR 2950 44 1020 0",
            text(EspLinkProtocol.calibrateWheel(session, epoch, seq, "RR", 2950, 44, 1020, false)))
    }

    @Test fun outOfRangeValuesAreRefusedOnTheHost() {
        fun refused(build: EspLinkProtocol.Build) = build is EspLinkProtocol.Build.Refused
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "XX", 2800, 43, 1000, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 0, 43, 1000, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 100001, 43, 1000, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 2800, 4, 1000, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 2800, 501, 1000, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 2800, 43, 499, true)))
        assertTrue(refused(EspLinkProtocol.calibrateWheel(session, epoch, seq, "LF", 2800, 43, 2001, true)))
        assertTrue(refused(EspLinkProtocol.gateStatus(0, epoch, seq)))
        assertTrue(refused(EspLinkProtocol.gateOpen(session, 0, seq)))
    }

    @Test fun parsesTheFirmwareGateSnapshot() {
        val raw = """{"ok":true,"result":"GATESTATUS","calibrationOnly":false,"closedLoopRequested":true,""" +
            """"latched":false,"enabled":true,"qualified":true,"hil":false,"refusal":"NONE",""" +
            """"calibratedMask":15,"cpr":[2800,2810,2820,2830],"diameterMm":[43,43,44,44],""" +
            """"compensation":[1000,1010,1020,1030]}"""
        val status = requireNotNull(EspGateStatus.parse(raw))
        assertEquals(listOf(2800, 2810, 2820, 2830), status.cpr)
        assertEquals(listOf(43, 43, 44, 44), status.diameterMm)
        assertEquals(listOf(1000, 1010, 1020, 1030), status.compensationPermille)
        assertTrue(status.qualified)
        assertTrue(status.gateEnabled)
        assertTrue(status.allWheelsCalibrated)
        assertEquals(4, (0..3).count { status.calibrated(wheel = it) })
        assertEquals("已合格（实体运动仍需 ARM 与租约）", status.refusalText())
    }

    @Test fun uncalibratedSnapshotIsReportedAsSuchNotAsQualified() {
        val raw = """{"ok":true,"result":"GATESTATUS","calibrationOnly":false,"closedLoopRequested":false,""" +
            """"latched":false,"enabled":false,"qualified":false,"hil":false,"refusal":"UNCALIBRATED",""" +
            """"calibratedMask":3,"cpr":[2800,2800,2800,2800],"diameterMm":[43,43,43,43],""" +
            """"compensation":[1000,1000,1000,1000]}"""
        val status = requireNotNull(EspGateStatus.parse(raw))
        assertTrue(!status.qualified)
        assertTrue(!status.allWheelsCalibrated)
        assertEquals(2, (0..3).count { status.calibrated(wheel = it) })
        assertEquals("UNCALIBRATED", status.refusalText())
    }

    @Test fun aNormalStatusFrameIsNeverReadAsGateState() {
        assertNull(EspGateStatus.parse("""{"ok":true,"result":"STATUS","counts":[1,2,3,4]}"""))
        assertNull(EspGateStatus.parse("not json at all"))
        assertNull(EspGateStatus.parse(""))
        // A truncated quad must not silently become a three-wheel record.
        assertNull(EspGateStatus.parse("""{"result":"GATESTATUS","cpr":[1,2,3],"diameterMm":[43,43,43,43],"compensation":[1000,1000,1000,1000]}"""))
    }

    @Test fun gateStatusOnlyAcceptsTheFourWheelShape() {
        val raw = """{"result":"GATESTATUS","cpr":[2800,2800,2800,2800],"diameterMm":[43,43,43,43],""" +
            """"compensation":[1000,1000,1000,1000],"calibratedMask":15,"qualified":true}"""
        val status = requireNotNull(EspGateStatus.parse(raw))
        assertEquals(15, status.calibratedMask)
        // Missing optional booleans default to closed/false, never to "allowed".
        assertTrue(!status.hil)
        assertTrue(!status.calibrationOnly)
    }
}
