package dev.mibot.core.navigation.planning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelocalizationRoamPolicyTest {

    @Test
    fun triesStationaryFirstThenAlternatesMoveAndTurnUntilLocalized() {
        val policy = RelocalizationRoamPolicy(
            RelocalizationRoamConfig(stationaryAttemptsBeforeRoam = 2, maxRoamSteps = 6),
        )
        val a1 = policy.nextAction(RelocalizationRoamInput(relocalized = false, frontClearanceMm = 800, nowMs = 1_000L))
        assertTrue(a1 is RelocalizationRoamAction.TryStationary)
        val a2 = policy.nextAction(RelocalizationRoamInput(relocalized = false, frontClearanceMm = 800, nowMs = 2_000L))
        assertTrue(a2 is RelocalizationRoamAction.TryStationary)

        val a3 = policy.nextAction(RelocalizationRoamInput(relocalized = false, frontClearanceMm = 900, leftClearanceMm = 700, rightClearanceMm = 400, nowMs = 3_000L))
        assertTrue(a3 is RelocalizationRoamAction.MoveForward)

        val a4 = policy.nextAction(RelocalizationRoamInput(relocalized = false, frontClearanceMm = 900, leftClearanceMm = 700, rightClearanceMm = 400, nowMs = 4_000L))
        assertTrue(a4 is RelocalizationRoamAction.RotateInPlace)
        assertTrue((a4 as RelocalizationRoamAction.RotateInPlace).angleDeg > 0.0)

        val done = policy.nextAction(RelocalizationRoamInput(relocalized = true, frontClearanceMm = 900, nowMs = 5_000L))
        assertTrue(done is RelocalizationRoamAction.Localized)
    }

    @Test
    fun abortsImmediatelyOnSafetyStopLiftOrChassisVoltageFloor() {
        val p1 = RelocalizationRoamPolicy()
        val r1 = p1.nextAction(RelocalizationRoamInput(relocalized = false, safetyStopActive = true, nowMs = 1_000L))
        assertEquals("SAFETY_STOP_ACTIVE", (r1 as RelocalizationRoamAction.Abort).reason)

        val p2 = RelocalizationRoamPolicy()
        val r2 = p2.nextAction(RelocalizationRoamInput(relocalized = false, liftedOrTilted = true, nowMs = 1_000L))
        assertEquals("LIFTED_OR_TILTED", (r2 as RelocalizationRoamAction.Abort).reason)

        val p3 = RelocalizationRoamPolicy()
        val r3 = p3.nextAction(RelocalizationRoamInput(relocalized = false, chassisVolts = 10.4, nowMs = 1_000L))
        assertEquals("CHASSIS_VOLTAGE_FLOOR", (r3 as RelocalizationRoamAction.Abort).reason)
    }

    @Test
    fun avoidsBlockedFrontByRotatingTowardMoreOpenSide() {
        val policy = RelocalizationRoamPolicy(RelocalizationRoamConfig(stationaryAttemptsBeforeRoam = 0))
        val action = policy.nextAction(
            RelocalizationRoamInput(
                relocalized = false,
                frontClearanceMm = 200,
                leftClearanceMm = 300,
                rightClearanceMm = 900,
                nowMs = 1_000L,
            ),
        )
        assertTrue(action is RelocalizationRoamAction.RotateInPlace)
        assertTrue((action as RelocalizationRoamAction.RotateInPlace).angleDeg < 0.0)
    }
}
