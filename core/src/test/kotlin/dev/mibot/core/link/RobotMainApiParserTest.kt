package dev.mibot.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RobotMainApiParserTest {
    private val odom = """{"ok":true,"result":"ODOMETRY","boot":123,"at":1000,
        "valid":true,"reason":"NONE","originId":2,"geometryCalibrated":false,
        "xMm":122.5,"yMm":-7.0,"headingDeg":37,"distanceMm":130,
        "linearMmS":44,"angularDps":2,"source":"FUSED"}"""
    private val imu = """{"ok":true,"boot":123,"imuValid":true,"imuReason":"NONE",
        "ageMs":22,"pitchDeg":-5.5,"rollDeg":2.25,"yawAngleDeg":38,
        "gyroDps":[0.5,0.2,1.1]}"""
    private val power = """{"ok":true,"result":"POWERSTATUS","boot":123,"present":true,"valid":true,
        "voltageValid":true,"currentValid":true,"busV":11.97,"currentA":0.0,
        "powerW":0.0,"chargeMah":14.3,"energyWh":0.17,
        "socValid":true,"socPercent":76,"reason":"OK"}"""

    @Test fun mapsMainFirmwareFieldsWithoutGuessingHistory() {
        val result = RobotMainApiParser.parseSnapshot(odom, power, imu)
        val s = assertIs<RobotStateResult.Ok<RobotSnapshot>>(result).value
        assertEquals("123", s.boot)
        assertEquals(122.5, s.pose?.xMm)
        assertEquals(-7.0, s.pose?.yMm)
        assertEquals(44.0, s.pose?.speedMmS)
        assertTrue(s.pose?.estimated == true)
        assertFalse(s.pose?.calibrated ?: true)
        assertEquals(-5.5, s.attitude?.pitchDeg)
        assertEquals(38.0, s.attitude?.yawDeg)
        assertEquals(listOf(0.5, 0.2, 1.1), s.attitude?.gyroDps)
        assertEquals(11.97, s.power?.voltageV)
        assertEquals(0.0, s.power?.currentA)
        assertEquals(0.0, s.power?.powerW)
        assertEquals(76.0, s.power?.socPercent)
        assertEquals(0.17, s.power?.consumedWh)
        assertNull(s.power?.runtimeMin)
        assertNull(s.task)
    }

    @Test fun noShuntDoesNotInventCurrentOrSoc() {
        val invalid = """{"ok":true,"result":"POWERSTATUS","boot":123,
            "voltageValid":true,"currentValid":false,"busV":12.0,"currentA":null,
            "powerW":null,"socValid":false,"socPercent":null,"reason":"SHUNT_INVALID"}"""
        val p = assertNotNull(assertIs<RobotStateResult.Ok<RobotSnapshot>>(
            RobotMainApiParser.parseSnapshot(odom, invalid, null)).value.power)
        assertEquals(12.0, p.voltageV)
        assertFalse(p.currentValid ?: true)
        assertNull(p.currentA)
        assertNull(p.powerW)
        assertNull(p.socPercent)
    }

    @Test fun validOdomSurvivesAbsentOptionalSensors() {
        val s = assertIs<RobotStateResult.Ok<RobotSnapshot>>(
            RobotMainApiParser.parseSnapshot(odom, null, null)).value
        assertTrue(s.pose?.valid == true)
        assertNull(s.power)
        assertNull(s.attitude)
    }

    @Test fun refusesCrossBootAndMissingOdomBoot() {
        assertIs<RobotStateResult.Malformed>(RobotMainApiParser.parseSnapshot(
            odom, """{"ok":true,"result":"POWERSTATUS","boot":999}""", imu))
        assertIs<RobotStateResult.MissingBoot>(RobotMainApiParser.parseSnapshot(
            """{"ok":true,"result":"ODOMETRY","valid":true}""", power, imu))
    }

    @Test fun unavailableOdomHasNoFakeZeroPosition() {
        val s = assertIs<RobotStateResult.Ok<RobotSnapshot>>(RobotMainApiParser.parseSnapshot(
            """{"ok":true,"result":"ODOMETRY","boot":123,"valid":false,"reason":"NO_ENCODER",
                "xMm":null,"yMm":null,"headingDeg":null}""", power, imu)).value
        assertFalse(s.pose?.valid ?: true)
        assertNull(s.pose?.xMm)
    }
}
