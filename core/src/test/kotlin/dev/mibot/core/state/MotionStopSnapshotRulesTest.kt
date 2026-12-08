package dev.mibot.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The snapshot builder is the only place the App turns STATUS fields into "the chassis is stopped".
 * It is deliberately conservative: missing measured cps (BLE STATUS) or an unknown e-stop latch can
 * never produce `stationary = true`.
 */
class MotionStopSnapshotRulesTest {
    private fun snapshot(
        boot: Long = 8,
        armed: Boolean = false,
        pwm: List<Int> = listOf(0, 0, 0, 0),
        cps: List<Double> = listOf(0.0, 0.0, 0.0, 0.0),
        latch: Boolean? = false,
    ) = MotionStopFirmwareSnapshotRules.fromStatus(
        firmwareBootId = boot,
        armed = armed,
        owner = "NONE",
        pwm = pwm,
        measuredCps = cps,
        estopLatched = latch,
        statusElapsedMs = 1_000,
        observedAtElapsedMs = 1_000,
    )

    @Test
    fun aDisarmedZeroOutputZeroSpeedUnlatchedBoardIsStationary() {
        val result = snapshot()
        assertTrue(result.stopped)
        assertTrue(result.stationary)
        assertEquals(false, result.estopLatched)
    }

    @Test
    fun anyLiveOutputOrArmedStateIsNotStopped() {
        assertFalse(snapshot(pwm = listOf(10, 0, 0, 0)).stopped)
        assertFalse(snapshot(pwm = listOf(0, 0, 0)).stopped) // partial array is not four wheels
        assertFalse(snapshot(armed = true).stopped)
        assertFalse(snapshot(boot = 0).stopped)
    }

    @Test
    fun measuredWheelSpeedMustBeZeroForAllFourWheels() {
        assertFalse(snapshot(cps = listOf(0.0, 2.0, 0.0, 0.0)).stationary)
        // BLE STATUS reports no cps. Missing is not zero: that link can never authorize a handshake.
        assertFalse(snapshot(cps = emptyList()).stationary)
        assertFalse(snapshot(cps = listOf(0.0, 0.0, 0.0)).stationary)
    }

    @Test
    fun theEstopLatchMustBeExplicitlyFalse() {
        assertFalse(snapshot(latch = true).stationary)
        assertFalse("unknown is not cleared", snapshot(latch = null).stationary)
    }

    @Test
    fun smallSpeedNoiseStillCountsAsZeroButOneWheelMovingDoesNot() {
        assertTrue(snapshot(cps = listOf(0.2, -0.2, 0.1, 0.0)).stationary)
        assertFalse(snapshot(cps = listOf(0.0, 0.6, 0.0, 0.0)).stationary)
        assertFalse(snapshot(cps = listOf(Double.NaN, 0.0, 0.0, 0.0)).stationary)
    }
}
