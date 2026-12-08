package dev.mibot.core.motion

import kotlin.math.PI
import kotlin.test.*
import org.junit.Test

/**
 * Software-level properties of the degrees -> counts conversion.
 *
 * Deliberately **not** tested: angular accuracy. The track width and counts-per-metre are placeholder
 * parameters, so any assertion of the form "90 degrees really turns 90 degrees" would be claiming a
 * measurement that has never been taken. What is tested is that the conversion is deterministic,
 * monotonic, correctly signed, and refuses what the firmware would refuse.
 */
class TurnAngleTest {
    private fun planned(plan: TurnAngle.Plan): TurnAngle.Plan.Planned {
        assertTrue(plan is TurnAngle.Plan.Planned, "expected a plan, was $plan")
        return plan as TurnAngle.Plan.Planned
    }

    private fun refusal(plan: TurnAngle.Plan): TurnAngle.Refusal {
        assertTrue(plan is TurnAngle.Plan.Refused, "expected a refusal, was $plan")
        return (plan as TurnAngle.Plan.Refused).reason
    }

    @Test fun positiveIsLeftAndNegativeIsRight() {
        val left = planned(TurnAngle.plan(90.0))
        val right = planned(TurnAngle.plan(-90.0))
        // Left: left side backwards, right side forwards, in LF/LR/RF/RR order.
        assertEquals(listOf(-1, -1, 1, 1), left.move.delta.map { it.compareTo(0) })
        // Right: the exact negation of left.
        assertEquals(left.move.delta.map { -it }, right.move.delta)
        assertEquals(left.magnitudePerSide, right.magnitudePerSide)
    }

    @Test fun bothSidesGetTheSameMagnitudeSoItIsNeverAPivot() {
        for (deg in listOf(1.0, 45.0, 90.0, -90.0, 180.0)) {
            val delta = planned(TurnAngle.plan(deg)).move.delta
            assertEquals(delta[0], delta[1], "left pair must match at $deg")
            assertEquals(delta[2], delta[3], "right pair must match at $deg")
            assertEquals(kotlin.math.abs(delta[0]), kotlin.math.abs(delta[2]),
                "both sides must share one magnitude at $deg, otherwise this is a pivot")
        }
    }

    @Test fun magnitudeGrowsWithAngle() {
        // Monotonic, not proportional-to-a-claimed-accuracy: doubling the angle must not shrink counts.
        var previous = 0
        for (deg in listOf(5.0, 10.0, 20.0, 45.0, 90.0, 180.0)) {
            val magnitude = planned(TurnAngle.plan(deg)).magnitudePerSide
            assertTrue(magnitude > previous, "counts must grow with the angle, stalled at $deg")
            previous = magnitude
        }
    }

    @Test fun sameInputAlwaysProducesTheSamePlan() {
        val first = planned(TurnAngle.plan(37.5, countsPerSecond = 300))
        repeat(5) { assertEquals(first, planned(TurnAngle.plan(37.5, countsPerSecond = 300))) }
    }

    @Test fun refusesZeroAndNonFiniteAngles() {
        assertEquals(TurnAngle.Refusal.ZERO_ANGLE, refusal(TurnAngle.plan(0.0)))
        assertEquals(TurnAngle.Refusal.NON_FINITE_ANGLE, refusal(TurnAngle.plan(Double.NaN)))
        assertEquals(TurnAngle.Refusal.NON_FINITE_ANGLE, refusal(TurnAngle.plan(Double.POSITIVE_INFINITY)))
    }

    @Test fun refusesBadCalibrationInsteadOfGuessing() {
        val zeroTrack = TurnAngle.TurnCalibration(trackWidthM = 0.0)
        assertEquals(TurnAngle.Refusal.BAD_CALIBRATION, refusal(TurnAngle.plan(90.0, calibration = zeroTrack)))
        val negativeTrack = TurnAngle.TurnCalibration(trackWidthM = -0.146)
        assertEquals(TurnAngle.Refusal.BAD_CALIBRATION, refusal(TurnAngle.plan(90.0, calibration = negativeTrack)))
        val nanTrack = TurnAngle.TurnCalibration(trackWidthM = Double.NaN)
        assertEquals(TurnAngle.Refusal.BAD_CALIBRATION, refusal(TurnAngle.plan(90.0, calibration = nanTrack)))
        val brokenDrive = TurnAngle.TurnCalibration(
            drive = DistanceCounts.Calibration(countsPerRev = 0.0))
        assertEquals(TurnAngle.Refusal.BAD_CALIBRATION, refusal(TurnAngle.plan(90.0, calibration = brokenDrive)))
    }

    @Test fun refusesAnglesOutsideTheFirmwareWindow() {
        // Too small: a hair of a degree cannot reach the firmware's non-zero floor.
        assertEquals(TurnAngle.Refusal.TOO_SMALL_ANGLE, refusal(TurnAngle.plan(0.0001)))
        // The same case after rounding to zero counts: a non-zero angle must still be reported as "too
        // small", never as "you asked for zero degrees".
        assertEquals(TurnAngle.Refusal.TOO_SMALL_ANGLE, refusal(TurnAngle.plan(1e-9)))
        // Too large: enough degrees to blow past the 20000-count per-wheel ceiling.
        assertEquals(TurnAngle.Refusal.TOO_LARGE_ANGLE, refusal(TurnAngle.plan(100_000.0)))
    }

    @Test fun refusesARateOutsideTheFirmwareRange() {
        assertEquals(TurnAngle.Refusal.BAD_RATE, refusal(TurnAngle.plan(90.0, countsPerSecond = 24)))
        assertEquals(TurnAngle.Refusal.BAD_RATE, refusal(TurnAngle.plan(90.0, countsPerSecond = 2001)))
        assertTrue(TurnAngle.plan(90.0, countsPerSecond = 25) is TurnAngle.Plan.Planned)
        assertTrue(TurnAngle.plan(90.0, countsPerSecond = 2000) is TurnAngle.Plan.Planned)
    }

    @Test fun theNominalPlanMatchesTheHandComputedArc() {
        // A guard against silent parameter drift, not an accuracy claim: the same formula written out.
        val drive = DistanceCounts.Calibration()
        val expected = (PI / 2 * TurnAngle.NOMINAL_TRACK_WIDTH_M / 2 * drive.countsPerMetre())
            .toInt()
        val actual = planned(TurnAngle.plan(90.0)).magnitudePerSide
        assertTrue(kotlin.math.abs(actual - expected) <= 1,
            "90 degrees should be about $expected counts, was $actual")
    }

    @Test fun residualIsTheShortWayRound() {
        assertEquals(0.0, TurnAngle.residualDegrees(90.0, 90.0), 1e-9)
        assertEquals(10.0, TurnAngle.residualDegrees(90.0, 80.0), 1e-9)
        assertEquals(-10.0, TurnAngle.residualDegrees(80.0, 90.0), 1e-9)
        // Wrapping: 350 -> 10 is +20 degrees, not -340.
        assertEquals(20.0, TurnAngle.residualDegrees(10.0, 350.0), 1e-9)
        assertEquals(-20.0, TurnAngle.residualDegrees(350.0, 10.0), 1e-9)
        // A yaw that reported unbounded stays inside the short arc too.
        assertEquals(10.0, TurnAngle.residualDegrees(370.0, 0.0), 1e-9)
        // Non-finite input must not silently look like "no error".
        assertTrue(TurnAngle.residualDegrees(Double.NaN, 0.0).isNaN())
        assertTrue(TurnAngle.residualDegrees(0.0, Double.NaN).isNaN())
    }

    @Test fun deadbandTreatsNoiseAsNoCorrectionButRejectsNonsense() {
        assertTrue(TurnAngle.withinDeadband(0.0))
        assertTrue(TurnAngle.withinDeadband(0.5))
        assertTrue(TurnAngle.withinDeadband(-0.5))
        assertFalse(TurnAngle.withinDeadband(0.51))
        // A negative or non-finite deadband must not be read as "everything is fine".
        assertFalse(TurnAngle.withinDeadband(0.1, deadbandDeg = -1.0))
        assertFalse(TurnAngle.withinDeadband(Double.NaN))
        assertFalse(TurnAngle.withinDeadband(0.1, deadbandDeg = Double.NaN))
    }

    @Test fun anUnknownTargetAndAnUnusableReadingNeverCloseTheLoop() {
        // The outer loop must not treat "I could not read the gyro" as "we are there".
        assertFalse(TurnAngle.withinDeadband(TurnAngle.residualDegrees(90.0, Double.NaN)))
    }
}
