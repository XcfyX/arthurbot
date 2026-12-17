package dev.mibot.core.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualBatteryPowerGovernorTest {

    @Test
    fun offDockNormalBandCutsUsbToPreserve3S() {
        val gov = DualBatteryPowerGovernor()
        val d = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 78,
                chassisVolts = 11.9,
                chassisSocPct = 70,
                nowMs = 1_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.OFF_DOCK_NORMAL, d.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, d.sysfsCommand)
        assertFalse(d.shouldTriggerAutoDock)
        assertFalse(d.shouldTriggerAutoUndock)
        assertTrue(d.allowMotionWhileCharging)
    }

    @Test
    fun offDockPhoneBelow60TopsUpFromHealthy3SWithHysteresisTo85() {
        val gov = DualBatteryPowerGovernor()
        val start = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 58,
                chassisVolts = 11.8,
                chassisSocPct = 65,
                nowMs = 1_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.OFF_DOCK_TOPPING_PHONE, start.mode)
        assertEquals(PhoneChargeSysfsCommand.CHARGE_PHONE, start.sysfsCommand)
        assertFalse(start.shouldTriggerAutoDock)

        // Hysteresis keeps topping up at 75%
        val mid = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 75,
                chassisVolts = 11.7,
                chassisSocPct = 60,
                nowMs = 2_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.OFF_DOCK_TOPPING_PHONE, mid.mode)
        assertEquals(PhoneChargeSysfsCommand.CHARGE_PHONE, mid.sysfsCommand)

        // Reaches 85% -> cuts USB back to normal
        val done = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 85,
                chassisVolts = 11.7,
                chassisSocPct = 58,
                nowMs = 3_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.OFF_DOCK_NORMAL, done.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, done.sysfsCommand)
    }

    @Test
    fun chassisLowAloneTriggersAutoDockAndIgnoresTransientSag() {
        val gov = DualBatteryPowerGovernor()
        // Transient voltage sag for 3 seconds does NOT trigger dock
        val sag1 = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 80,
                chassisVolts = 11.0,
                chassisSocPct = 35,
                nowMs = 1_000L,
            ),
        )
        assertFalse(sag1.shouldTriggerAutoDock)

        // Sustained > 10s triggers NEED_DOCK_LOW_CHASSIS
        val sag2 = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 80,
                chassisVolts = 11.0,
                chassisSocPct = 35,
                nowMs = 12_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.NEED_DOCK_LOW_CHASSIS, sag2.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, sag2.sysfsCommand)
        assertTrue(sag2.shouldTriggerAutoDock)
    }

    @Test
    fun dualLowPhoneBelow50And3SReserveLowTriggersAutoDock() {
        val gov = DualBatteryPowerGovernor()
        val d = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 48,
                chassisVolts = 11.3,
                chassisSocPct = 28,
                nowMs = 1_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.NEED_DOCK_DUAL_LOW, d.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, d.sysfsCommand)
        assertTrue(d.shouldTriggerAutoDock)
    }

    @Test
    fun dockingActiveCutsUsbImmediately() {
        val gov = DualBatteryPowerGovernor()
        val d = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 45,
                chassisVolts = 11.5,
                chassisSocPct = 40,
                isDockingActive = true,
                nowMs = 1_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.DOCKING_CONSERVE, d.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, d.sysfsCommand)
    }

    @Test
    fun onDockChargesPhoneTo100ThenBypassThenAutoUndocksWhenBothFull() {
        val gov = DualBatteryPowerGovernor()

        val chargingBoth = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 82,
                chassisVolts = 12.1,
                chassisSocPct = 70,
                isDocked = true,
                nowMs = 1_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.ON_DOCK_CHARGING_PHONE, chargingBoth.mode)
        assertEquals(PhoneChargeSysfsCommand.CHARGE_PHONE, chargingBoth.sysfsCommand)
        assertFalse(chargingBoth.shouldTriggerAutoUndock)

        // Phone hits 100%, 3S still charging -> bypass phone
        val phoneFull = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.35,
                chassisSocPct = 88,
                isDocked = true,
                nowMs = 10_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.ON_DOCK_PHONE_FULL_CHARGING_3S, phoneFull.mode)
        assertEquals(PhoneChargeSysfsCommand.BYPASS_FULL, phoneFull.sysfsCommand)
        assertFalse(phoneFull.shouldTriggerAutoUndock)

        // 3S hits 12.55V but still drawing 0.45A CV charge -> must NOT start full timer yet
        val stillCvCharging = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.55,
                chassisSocPct = 99,
                chassisCurrentA = 0.45,
                isDocked = true,
                nowMs = 15_000L,
            ),
        )
        assertFalse(stillCvCharging.shouldTriggerAutoUndock)

        // 3S hits 12.56V with tapered current <= 0.15A (starts 180s steady timer)
        val steadyStart = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.56,
                chassisSocPct = 99,
                chassisCurrentA = 0.08,
                isDocked = true,
                nowMs = 20_000L,
            ),
        )
        assertFalse(steadyStart.shouldTriggerAutoUndock)

        // After 180s steady -> both full -> stay on BYPASS_FULL until actual undock begins (prevents night oscillation)
        val bothFull = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.56,
                chassisSocPct = 99,
                chassisCurrentA = 0.06,
                isDocked = true,
                nowMs = 205_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.ON_DOCK_BOTH_FULL_READY_UNDOCK, bothFull.mode)
        assertEquals(PhoneChargeSysfsCommand.BYPASS_FULL, bothFull.sysfsCommand)
        assertTrue(bothFull.shouldTriggerAutoUndock)

        // Once undocking actually starts -> CUT_USB
        val undocking = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.55,
                chassisSocPct = 99,
                isDocked = false,
                isUndockingActive = true,
                nowMs = 206_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.UNDOCKING, undocking.mode)
        assertEquals(PhoneChargeSysfsCommand.CUT_USB, undocking.sysfsCommand)
    }

    @Test
    fun realCarIdleQuiescentCurrentPassesFullCheckAndDriftedSocIsIgnoredWhenBusVHealthy() {
        val gov = DualBatteryPowerGovernor()
        // ArthurBot on-dock quiescent draw ~0.19A at 12.57V should still pass 180s full check
        val t0 = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.57,
                chassisSocPct = 48,
                chassisCurrentA = 0.19,
                isDocked = true,
                nowMs = 1_000L,
            ),
        )
        assertFalse(t0.shouldTriggerAutoUndock)
        val t1 = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 100,
                chassisVolts = 12.57,
                chassisSocPct = 48,
                chassisCurrentA = 0.19,
                isDocked = true,
                nowMs = 185_000L,
            ),
        )
        assertTrue(t1.shouldTriggerAutoUndock)

        // Off-dock with drifted soc=15% but healthy busV=12.30V must NOT falsely trigger low-battery auto-dock
        val offHealthy = gov.evaluate(
            DualBatteryTelemetry(
                phoneBatteryPct = 80,
                chassisVolts = 12.30,
                chassisSocPct = 15,
                isDocked = false,
                nowMs = 200_000L,
            ),
        )
        assertEquals(DualBatteryPowerMode.OFF_DOCK_NORMAL, offHealthy.mode)
        assertFalse(offHealthy.shouldTriggerAutoDock)
    }
}
