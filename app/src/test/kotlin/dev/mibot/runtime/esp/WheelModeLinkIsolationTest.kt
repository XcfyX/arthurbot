package dev.mibot.runtime.esp

import dev.mibot.runtime.esp.ble.EspBleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelModeLinkIsolationTest {

    private val healthyWifi = EspWifiState(
        connection = "CONNECTED",
        session = 7L,
        wheelMask = 2,
        wheelMaskKnown = true,
        degraded = true,
        manualPwmCeiling = 120,
        wheelModeResult = "WHEELMASK_OK",
    )

    private val connectedBle = EspBleState(
        connection = "CONNECTED",
        wheelModeResult = "WHEELMASK_OK",
    )

    @Test
    fun `B6a-09 BLE_ONLY never falls back to wifi when ble is disconnected`() {
        val state = WheelModeLink.resolve(
            activeLink = "WIFI",
            wifi = healthyWifi,
            wifiFresh = true,
            ble = EspBleState(connection = "DISCONNECTED"),
            mode = EspControlMode.BLE_ONLY.name,
        )
        assertEquals("NONE", state.link)
        assertFalse(state.commandReachable)
        assertFalse(state.maskKnown)
        assertEquals(255, state.manualPwmCeiling)
    }

    @Test
    fun `B6a-09 BLE_ONLY selects ble even while wifi is fresh`() {
        val state = WheelModeLink.resolve(
            activeLink = "NONE",
            wifi = healthyWifi,
            wifiFresh = true,
            ble = connectedBle,
            mode = EspControlMode.BLE_ONLY.name,
        )
        assertEquals("BLE", state.link)
        assertTrue(state.commandReachable)
    }

    @Test
    fun `B6a-09 WIFI_ONLY never falls back to ble when wifi is stale`() {
        val state = WheelModeLink.resolve(
            activeLink = "BLE",
            wifi = healthyWifi,
            wifiFresh = false,
            ble = connectedBle,
            mode = EspControlMode.WIFI_ONLY.name,
        )
        assertEquals("NONE", state.link)
        assertFalse(state.commandReachable)
    }

    @Test
    fun `B6a-09 USB_ONLY isolates from wifi and ble and reads fresh usb status`() {
        val staleUsb = WheelModeLink.resolve(
            activeLink = "USB",
            wifi = healthyWifi,
            wifiFresh = true,
            ble = connectedBle,
            mode = EspControlMode.USB_ONLY.name,
            usb = UsbWheelModeSnapshot(connected = true, fresh = false, wheelMask = 4, wheelMaskKnown = true),
        )
        assertEquals("NONE", staleUsb.link)
        assertFalse(staleUsb.commandReachable)
        assertFalse(staleUsb.maskKnown)

        val freshUsb = WheelModeLink.resolve(
            activeLink = "USB",
            wifi = healthyWifi,
            wifiFresh = true,
            ble = connectedBle,
            mode = EspControlMode.USB_ONLY.name,
            usb = UsbWheelModeSnapshot(
                connected = true,
                fresh = true,
                wheelMask = 4,
                wheelMaskKnown = true,
                degraded = true,
                manualPwmCeiling = 120,
            ),
        )
        assertEquals("NONE", freshUsb.link)
        assertFalse(freshUsb.commandReachable)
        assertTrue(freshUsb.maskKnown)
        assertEquals(4, freshUsb.mask)
        assertTrue(freshUsb.degraded)
        assertEquals(120, freshUsb.manualPwmCeiling)
    }
}
