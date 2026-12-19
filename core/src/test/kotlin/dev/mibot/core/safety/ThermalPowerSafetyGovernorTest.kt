package dev.mibot.core.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPowerSafetyGovernorTest {

    @Test
    fun nominalConditionsAllowFullMotionAndVision() {
        val governor = ThermalPowerSafetyGovernor()
        val d = governor.evaluate(
            ThermalPowerTelemetry(
                phoneBatteryPct = 85,
                phoneTempC = 31.5,
                isCharging = false,
                chassisVolts = 11.8
            )
        )

        assertEquals(PowerThermalMode.NOMINAL, d.mode)
        assertTrue(d.allowMotorArm)
        assertEquals(1.0, d.motionScale, 1e-6)
        assertFalse(d.mustReturnHome)
        assertFalse(d.mustHaltImmediately)
        assertTrue(d.allowVisionCapture)
        assertEquals(1, d.visionIntervalMultiplier)
        assertFalse(d.shouldNotifyWechat)
        assertNull(d.alertSummary)
    }

    @Test
    fun chargingLocksMotorsForSafeDesktopMode() {
        val governor = ThermalPowerSafetyGovernor()
        val d = governor.evaluate(
            ThermalPowerTelemetry(
                phoneBatteryPct = 95,
                phoneTempC = 30.0,
                isCharging = true,
                chassisVolts = 12.1
            )
        )

        assertEquals(PowerThermalMode.CHARGING_DESKTOP_ONLY, d.mode)
        assertFalse(d.allowMotorArm)
        assertEquals(0.0, d.motionScale, 1e-6)
        assertFalse(d.mustHaltImmediately)
        assertTrue(d.allowVisionCapture)
    }

    @Test
    fun externalEstopOverridesChargingAndNominalState() {
        val governor = ThermalPowerSafetyGovernor()
        val d = governor.evaluate(
            ThermalPowerTelemetry(
                phoneBatteryPct = 100,
                phoneTempC = 28.0,
                isCharging = true,
                externalEstopActive = true
            )
        )

        assertEquals(PowerThermalMode.CRITICAL_HALT, d.mode)
        assertFalse(d.allowMotorArm)
        assertEquals(0.0, d.motionScale, 1e-6)
        assertTrue(d.mustHaltImmediately)
        assertTrue(d.shouldNotifyWechat)
        assertNotNull(d.alertSummary)
    }

    @Test
    fun thermalThrottleAppliesHysteresisToPreventOscillation() {
        val governor = ThermalPowerSafetyGovernor()

        val throttled = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 70, phoneTempC = 42.5))
        assertEquals(PowerThermalMode.THERMAL_THROTTLE, throttled.mode)
        assertTrue(throttled.allowMotorArm)
        assertEquals(0.65, throttled.motionScale, 1e-6)
        assertEquals(2, throttled.visionIntervalMultiplier)

        // Still inside hysteresis band (40.0..42.0): remains throttled
        val stillThrottled = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 70, phoneTempC = 41.0))
        assertEquals(PowerThermalMode.THERMAL_THROTTLE, stillThrottled.mode)

        // Drops below 40.0°C: recovers to nominal
        val recovered = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 70, phoneTempC = 39.8))
        assertEquals(PowerThermalMode.NOMINAL, recovered.mode)
        assertEquals(1.0, recovered.motionScale, 1e-6)
    }

    @Test
    fun criticalTemperatureHaltsImmediatelyAndNotifiesOnlyOnTransition() {
        val governor = ThermalPowerSafetyGovernor()

        val first = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 65, phoneTempC = 46.4))
        assertEquals(PowerThermalMode.CRITICAL_HALT, first.mode)
        assertFalse(first.allowMotorArm)
        assertTrue(first.mustHaltImmediately)
        assertFalse(first.allowVisionCapture)
        assertTrue(first.shouldNotifyWechat)
        assertTrue(first.alertSummary!!.contains("46.4"))

        // Repeated evaluation in same critical state suppresses duplicate alert spam
        val second = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 65, phoneTempC = 46.8))
        assertEquals(PowerThermalMode.CRITICAL_HALT, second.mode)
        assertFalse(second.shouldNotifyWechat)
        assertNull(second.alertSummary)
    }

    @Test
    fun lowPhoneOrChassisPowerTriggersReturnHomeThenCriticalCutoff() {
        val governor = ThermalPowerSafetyGovernor()

        val returnHome = governor.evaluate(
            ThermalPowerTelemetry(phoneBatteryPct = 60, phoneTempC = 30.0, chassisVolts = 10.7)
        )
        assertEquals(PowerThermalMode.RETURN_HOME_CONSERVE, returnHome.mode)
        assertTrue(returnHome.allowMotorArm)
        assertTrue(returnHome.mustReturnHome)
        assertEquals(0.60, returnHome.motionScale, 1e-6)
        assertTrue(returnHome.shouldNotifyWechat)

        val cutoff = governor.evaluate(
            ThermalPowerTelemetry(phoneBatteryPct = 60, phoneTempC = 30.0, chassisVolts = 10.1)
        )
        assertEquals(PowerThermalMode.CRITICAL_HALT, cutoff.mode)
        assertFalse(cutoff.allowMotorArm)
        assertTrue(cutoff.mustHaltImmediately)
        assertTrue(cutoff.shouldNotifyWechat)

        // Plugged into charger -> notifies recovery into safe desktop charging mode
        val docked = governor.evaluate(
            ThermalPowerTelemetry(phoneBatteryPct = 60, phoneTempC = 30.0, isCharging = true, chassisVolts = 10.5)
        )
        assertEquals(PowerThermalMode.CHARGING_DESKTOP_ONLY, docked.mode)
        assertFalse(docked.allowMotorArm)
        assertTrue(docked.shouldNotifyWechat)
    }

    @Test
    fun nonFiniteTemperatureFailsClosedToCriticalHalt() {
        val governor = ThermalPowerSafetyGovernor()
        val d = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 80, phoneTempC = Double.NaN))
        assertEquals(PowerThermalMode.CRITICAL_HALT, d.mode)
        assertFalse(d.allowMotorArm)
        assertTrue(d.mustHaltImmediately)
    }

    @Test
    fun resetClearsLatchedHysteresisState() {
        val governor = ThermalPowerSafetyGovernor()
        governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 70, phoneTempC = 43.0))
        governor.reset()

        val afterReset = governor.evaluate(ThermalPowerTelemetry(phoneBatteryPct = 70, phoneTempC = 41.0))
        assertEquals(PowerThermalMode.NOMINAL, afterReset.mode)
    }
}
