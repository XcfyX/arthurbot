package dev.mibot.runtime.esp

import dev.mibot.core.ble.EspBleProtocol
import dev.mibot.runtime.esp.ble.EspBleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wheel-mode entry is gated by "can a WHEELMASK frame reach the ESP", never by "does this link
 * currently report a mask". D041: BLE, Wi-Fi and USB are equal transports, and a missing telemetry
 * field may hide the current value but must not hide the setting.
 */
class WheelModeLinkTest {

    private fun wifi(
        connection: String = "DISCONNECTED",
        session: Long = 0,
        maskKnown: Boolean = false,
        mask: Int = 0,
        degraded: Boolean = false,
        suspect: Int = 0,
        ceiling: Int = 255,
        receipt: String = "NOT_SENT",
    ) = EspWifiState(
        connection = connection, session = session, wheelMaskKnown = maskKnown,
        wheelMask = mask, degraded = degraded, autoSuspect = suspect,
        manualPwmCeiling = ceiling, wheelModeResult = receipt,
    )

    private fun bleStatus(mask: Int? = null, degraded: Boolean? = null, suspect: Int? = null,
                          ceiling: Int? = null) = EspBleProtocol.Status(
        boot = 7, session = 9, epoch = 1, at = 100, firmware = "fixture", source = 1,
        armed = false, fault = false, network = 1, bleConnections = 1,
        pwm = listOf(0, 0, 0, 0), counts = listOf(0, 0, 0, 0),
        wheelMask = mask, degraded = degraded, autoSuspect = suspect, manualPwmCeiling = ceiling,
    )

    private fun ble(connection: String = "CONNECTED", telemetry: EspBleProtocol.Status? = bleStatus(),
                   receipt: String = "NOT_SENT") = EspBleState(
        connection = connection, telemetry = telemetry, wheelModeResult = receipt,
    )

    @Test fun bleWithUnknownMaskIsStillSettable() {
        val state = WheelModeLink.resolve("BLE", wifi(), wifiFresh = false, ble = ble(telemetry = bleStatus()))
        assertEquals("BLE", state.link)
        assertTrue(state.commandReachable)
        assertFalse(state.maskKnown)
    }

    @Test fun bleMaskAndDegradedFieldsAreConsumedWhenTheFirmwareReportsThem() {
        val state = WheelModeLink.resolve("BLE", wifi(), wifiFresh = false,
            ble = ble(telemetry = bleStatus(mask = 4, degraded = true, suspect = 8, ceiling = 120)))
        assertEquals("BLE", state.link)
        assertTrue(state.commandReachable)
        assertTrue(state.maskKnown)
        assertEquals(4, state.mask)
        assertTrue(state.degraded)
        assertEquals(8, state.autoSuspect)
        assertEquals(120, state.manualPwmCeiling)
    }

    @Test fun selectedWifiKeepsItsMaskWhileBothLinksAreHealthy() {
        val state = WheelModeLink.resolve("WIFI",
            wifi(connection = "CONNECTED", session = 30, maskKnown = true, mask = 2, receipt = "WHEELMASK_OK"),
            wifiFresh = true, ble = ble(telemetry = bleStatus(mask = 4)))
        assertEquals("WIFI", state.link)
        assertEquals(2, state.mask)
        assertTrue(state.maskKnown)
        assertEquals("WHEELMASK_OK", state.receipt)
    }

    @Test fun staleWifiFallsBackToTheLiveBleCommandChannel() {
        val state = WheelModeLink.resolve("WIFI",
            wifi(connection = "CONNECTED", session = 30, maskKnown = true, mask = 2),
            wifiFresh = false, ble = ble(telemetry = bleStatus(mask = 4)))
        assertEquals("BLE", state.link)
        assertEquals(4, state.mask)
    }

    @Test fun noReachableCommandChannelKeepsTheEntryClosed() {
        val state = WheelModeLink.resolve("NONE",
            wifi(connection = "DISCONNECTED"), wifiFresh = false,
            ble = ble(connection = "DISCONNECTED"))
        assertEquals("NONE", state.link)
        assertFalse(state.commandReachable)
    }

    @Test fun bleOnlyButNoTelemetryStillHasACommandChannel() {
        val state = WheelModeLink.resolve("BLE", wifi(), wifiFresh = false,
            ble = ble(telemetry = null))
        assertEquals("BLE", state.link)
        assertTrue(state.commandReachable)
        assertFalse(state.maskKnown)
    }

    /**
     * D041 link parity: both transports must project the same firmware truth. The test used to assert
     * only which link was selected, so a BLE branch that ignored `wheelMask` (or a Wi-Fi branch that
     * dropped `degraded`) could disagree while every assertion stayed green.
     */
    @Test fun bothLinksReportTheSameMaskAndDegradedModeForTheSameFirmwareState() {
        val wifiState = wifi(connection = "CONNECTED", session = 30, maskKnown = true, mask = 4,
            degraded = true, suspect = 8, ceiling = 120, receipt = "WHEELMASK_OK")
        val bleState = ble(telemetry = bleStatus(mask = 4, degraded = true, suspect = 8, ceiling = 120),
            receipt = "WHEELMASK_OK")
        val overWifi = WheelModeLink.resolve("WIFI", wifiState, wifiFresh = true, ble = bleState)
        val overBle = WheelModeLink.resolve("BLE", wifiState, wifiFresh = true, ble = bleState)
        assertEquals("WIFI", overWifi.link)
        assertEquals("BLE", overBle.link)
        // Every value a user reads must agree across the transport carrying it.
        assertEquals(overWifi.mask, overBle.mask)
        assertEquals(overWifi.maskKnown, overBle.maskKnown)
        assertEquals(overWifi.degraded, overBle.degraded)
        assertEquals(overWifi.autoSuspect, overBle.autoSuspect)
        assertEquals(overWifi.manualPwmCeiling, overBle.manualPwmCeiling)
        assertEquals(overWifi.receipt, overBle.receipt)
        assertEquals(4, overBle.mask)
        assertTrue(overBle.maskKnown)
        assertTrue(overBle.degraded)
        assertEquals(8, overBle.autoSuspect)
        assertEquals(120, overBle.manualPwmCeiling)
    }

    @Test fun aLinkThatDidNotReportTheFieldDoesNotInheritTheOtherLinksMask() {
        // Wi-Fi knows the mask; the BLE STATUS predates the field. Selecting BLE must show "unknown",
        // never Wi-Fi's value and never a fabricated zero that reads as "all wheels enabled".
        val wifiState = wifi(connection = "CONNECTED", session = 30, maskKnown = true, mask = 8, degraded = true)
        val bleState = ble(telemetry = bleStatus()) // wheelMask null
        val overBle = WheelModeLink.resolve("BLE", wifiState, wifiFresh = true, ble = bleState)
        assertEquals("BLE", overBle.link)
        assertFalse("an unreported BLE mask must stay unknown", overBle.maskKnown)
        assertEquals("the unknown value must not be Wi-Fi's 8", 0, overBle.mask)
        assertFalse("an unreported BLE mask must not inherit Wi-Fi's degraded flag", overBle.degraded)
    }
}
