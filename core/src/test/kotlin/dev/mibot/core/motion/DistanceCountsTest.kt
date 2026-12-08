package dev.mibot.core.motion

import dev.mibot.core.link.EspCountGoalFeedback
import dev.mibot.core.link.EspLinkProtocol
import kotlin.test.*

class DistanceCountsTest {
    private val default = DistanceCounts.Calibration()
    private fun moveOf(plan: DistanceCounts.Plan): DistanceCounts.Plan.Move =
        assertIs<DistanceCounts.Plan.Move>(plan)

    @Test fun nominalCalibrationIsThePlaceholderInitialValue() {
        assertEquals(2800.0, DistanceCounts.NOMINAL_COUNTS_PER_REV)
        assertEquals(0.043, DistanceCounts.NOMINAL_WHEEL_DIAMETER_M)
        assertEquals(20727.15537940963, default.countsPerMetre(), 1e-6)
    }

    @Test fun twentyCentimetresIsTheKnownCountMagnitude() {
        val move = moveOf(DistanceCounts.straight(20))
        assertEquals(listOf(4145, 4145, 4145, 4145), move.delta)
        assertEquals(400, move.countsPerSecond)
    }

    @Test fun forwardIsPositiveAndBackwardIsNegated() {
        val forward = moveOf(DistanceCounts.straight(20)).delta
        val backward = moveOf(DistanceCounts.straight(-20)).delta
        assertTrue(forward.all { it > 0 })
        assertEquals(forward, backward.map { -it })
    }

    @Test fun allFourWheelsShareOneMagnitudeForAStraightRun() {
        val delta = moveOf(DistanceCounts.straight(30)).delta
        assertEquals(4, delta.size) // order is LF, LR, RF, RR
        assertEquals(1, delta.map { kotlin.math.abs(it) }.distinct().size)
    }

    @Test fun magnitudeGrowsWithDistanceWithinRounding() {
        val twenty = kotlin.math.abs(moveOf(DistanceCounts.straight(20)).delta[0])
        val forty = kotlin.math.abs(moveOf(DistanceCounts.straight(40)).delta[0])
        assertTrue(kotlin.math.abs(forty - 2 * twenty) <= 1)
    }

    @Test fun planningIsDeterministic() {
        assertEquals(DistanceCounts.straight(37), DistanceCounts.straight(37))
    }

    @Test fun everyPlanIsAcceptedByTheFirmwareCommandBuilder() {
        for (cm in listOf(1, 5, 20, 50, 96, -20, -96)) {
            val move = moveOf(DistanceCounts.straight(cm))
            assertTrue(
                EspLinkProtocol.moveCounts(7, 1, 3, move.delta, move.countsPerSecond, 200, 1000) is EspLinkProtocol.Build.Ok,
                "cm=$cm must be wire-valid",
            )
        }
    }

    @Test fun distancesOutsideTheFirmwareCountWindowAreRefused() {
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(0)).let {
            assertEquals(DistanceCounts.Reason.ZERO_DISTANCE, it.reason)
        }
        // ~96 cm is the software ceiling with the nominal calibration; 97 cm already exceeds 20000 counts.
        assertEquals(19898, moveOf(DistanceCounts.straight(96)).delta[0])
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(97)).let {
            assertEquals(DistanceCounts.Reason.ABOVE_FIRMWARE_CEILING, it.reason)
        }
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(-1000)).let {
            assertEquals(DistanceCounts.Reason.ABOVE_FIRMWARE_CEILING, it.reason)
        }
    }

    @Test fun tinyGoalsBelowTheFirmwareFloorAreRefused() {
        val tiny = DistanceCounts.Calibration(countsPerRev = 10.0, wheelDiameterM = 1.0)
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(1, calibration = tiny)).let {
            assertEquals(DistanceCounts.Reason.BELOW_FIRMWARE_FLOOR, it.reason)
        }
    }

    @Test fun badCalibrationAndBadRateAreRefused() {
        assertIs<DistanceCounts.Plan.Refused>(
            DistanceCounts.straight(20, calibration = DistanceCounts.Calibration(wheelDiameterM = 0.0)),
        ).let { assertEquals(DistanceCounts.Reason.BAD_CALIBRATION, it.reason) }
        assertIs<DistanceCounts.Plan.Refused>(
            DistanceCounts.straight(20, calibration = DistanceCounts.Calibration(wheelDiameterM = -0.043)),
        ).let { assertEquals(DistanceCounts.Reason.BAD_CALIBRATION, it.reason) }
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(20, countsPerSecond = 24)).let {
            assertEquals(DistanceCounts.Reason.BAD_RATE, it.reason)
        }
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.straight(20, countsPerSecond = 2001)).let {
            assertEquals(DistanceCounts.Reason.BAD_RATE, it.reason)
        }
    }

    @Test fun correctionEntryPointScalesTheCalibrationToMeasuredTravel() {
        // Commanded 20 cm but physically travelled 21 cm -> scale the counts down by 20/21.
        val corrected = default.corrected(commandedCm = 20, measuredCm = 21)
        assertEquals(20727.15537940963 * 20 / 21, corrected.countsPerMetre(), 1e-6)
        assertEquals(3948, moveOf(DistanceCounts.straight(20, calibration = corrected)).delta[0])
        assertTrue(
            kotlin.math.abs(moveOf(DistanceCounts.straight(20, calibration = corrected)).delta[0]) <
                kotlin.math.abs(moveOf(DistanceCounts.straight(20)).delta[0]),
        )
    }

    @Test fun correctionEntryPointIsANoOpWhenAScaleIsUndefined() {
        assertEquals(default, default.corrected(commandedCm = 0, measuredCm = 21))
        assertEquals(default, default.corrected(commandedCm = 20, measuredCm = 0))
    }

    private fun goalJson(state: String, reason: String, delta: List<Int>, progress: List<Int>) =
        """{"protocol":"ESP-COMM/1.1","boot":71,"at":500,"session":7,"epoch":2,"seq":9,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":7,"epoch":1,"seq":3,"state":"$state","reason":"$reason","delta":[${delta.joinToString(",")}],"progress":[${progress.joinToString(",")}]}}"""

    @Test fun leftTurnDrivesLeftWheelsBackwardAndRightWheelsForward() {
        val move = moveOf(DistanceCounts.turn(100, 120, DistanceCounts.Direction.LEFT))
        // LF, LR, RF, RR
        assertEquals(listOf(-100, -100, 120, 120), move.delta)
    }

    @Test fun rightTurnIsExactlyTheNegationOfLeftTurn() {
        val left = moveOf(DistanceCounts.turn(100, 120, DistanceCounts.Direction.LEFT)).delta
        val right = moveOf(DistanceCounts.turn(100, 120, DistanceCounts.Direction.RIGHT)).delta
        assertEquals(left, right.map { -it })
    }

    @Test fun theSignIsOwnedHereSoCallersMustNotPreSignCounts() {
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.turn(-100, 100, DistanceCounts.Direction.LEFT)).let {
            assertEquals(DistanceCounts.Reason.NEGATIVE_MAGNITUDE, it.reason)
        }
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.turn(100, -100, DistanceCounts.Direction.LEFT)).let {
            assertEquals(DistanceCounts.Reason.NEGATIVE_MAGNITUDE, it.reason)
        }
    }

    @Test fun anAllZeroTurnIsRefusedButAPivotAboutOneSideIsAllowed() {
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.turn(0, 0, DistanceCounts.Direction.LEFT)).let {
            assertEquals(DistanceCounts.Reason.ZERO_TURN, it.reason)
        }
        assertEquals(listOf(0, 0, 100, 100), moveOf(DistanceCounts.turn(0, 100, DistanceCounts.Direction.LEFT)).delta)
        // RIGHT drives the left wheels forward, so a left-side-only magnitude stays positive.
        assertEquals(listOf(100, 100, 0, 0), moveOf(DistanceCounts.turn(100, 0, DistanceCounts.Direction.RIGHT)).delta)
    }

    @Test fun turnMagnitudesRespectTheFirmwareWindow() {
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.turn(20001, 100, DistanceCounts.Direction.LEFT)).let {
            assertEquals(DistanceCounts.Reason.ABOVE_FIRMWARE_CEILING, it.reason)
        }
        assertIs<DistanceCounts.Plan.Refused>(DistanceCounts.turn(100, 1, DistanceCounts.Direction.LEFT)).let {
            assertEquals(DistanceCounts.Reason.BELOW_FIRMWARE_FLOOR, it.reason)
        }
        assertIs<DistanceCounts.Plan.Refused>(
            DistanceCounts.turn(100, 100, DistanceCounts.Direction.LEFT, countsPerSecond = 24),
        ).let { assertEquals(DistanceCounts.Reason.BAD_RATE, it.reason) }
    }

    @Test fun everyTurnIsAcceptedByTheFirmwareCommandBuilder() {
        for (direction in DistanceCounts.Direction.entries) {
            for (counts in listOf(8, 20, 500, 20000)) {
                val move = moveOf(DistanceCounts.turn(counts, counts, direction))
                assertTrue(
                    EspLinkProtocol.moveCounts(7, 1, 3, move.delta, move.countsPerSecond, 200, 1000) is EspLinkProtocol.Build.Ok,
                    "$direction $counts must be wire-valid",
                )
            }
        }
        assertEquals(DistanceCounts.turn(250, 250, DistanceCounts.Direction.LEFT), DistanceCounts.turn(250, 250, DistanceCounts.Direction.LEFT))
    }

    @Test fun aPlannedGoalIsARequestAndCompletionMustEchoTheExactPlannedCounts() {
        val move = moveOf(DistanceCounts.straight(20))
        val accepted = assertNotNull(
            EspCountGoalFeedback.parse(goalJson("COMPLETED", "ENCODER_SETTLED", move.delta, move.delta).toByteArray()),
        )
        assertTrue(accepted.completedFor(71, 7, 1, 3, move.delta))
        // A drift beyond the firmware tolerance must not be read as completion.
        val drift = assertNotNull(
            EspCountGoalFeedback.parse(
                goalJson("COMPLETED", "ENCODER_SETTLED", move.delta, move.delta.map { it + 9 }).toByteArray(),
            ),
        )
        assertFalse(drift.completedFor(71, 7, 1, 3, move.delta))
        // And a cancelled/faulted terminal state is never completion either.
        for (state in listOf("RUNNING", "SETTLING", "CANCELLED", "FAULT")) {
            val terminal = assertNotNull(
                EspCountGoalFeedback.parse(goalJson(state, "REVOKED", move.delta, move.delta).toByteArray()),
            )
            assertFalse(terminal.completedFor(71, 7, 1, 3, move.delta), "state=$state must not complete")
        }
    }
}
