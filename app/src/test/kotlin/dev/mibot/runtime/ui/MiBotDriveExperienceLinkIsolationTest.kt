package dev.mibot.runtime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiBotDriveExperienceLinkIsolationTest {

    @Test
    fun `B6a-09 USB_ONLY estop ignores stale wifi and ble latches`() {
        val unlatched = resolveDriveEstop(
            mode = "USB_ONLY",
            wifiLatched = true,
            wifiReason = "WIFI_ESTOP",
            bleLatched = true,
            usbLatched = false,
            usbReason = "NONE",
        )
        assertFalse(unlatched.latched)

        val latched = resolveDriveEstop(
            mode = "USB_ONLY",
            wifiLatched = false,
            wifiReason = "NONE",
            bleLatched = false,
            usbLatched = true,
            usbReason = "USB_ESTOP",
        )
        assertTrue(latched.latched)
        assertEquals("USB_ESTOP", latched.reason)
    }

    @Test
    fun `B6a-09 BLE_ONLY estop ignores wifi latch`() {
        val result = resolveDriveEstop(
            mode = "BLE_ONLY",
            wifiLatched = true,
            wifiReason = "WIFI_ESTOP",
            bleLatched = false,
            usbLatched = true,
            usbReason = "USB_ESTOP",
        )
        assertFalse(result.latched)
    }

    @Test
    fun `B6a-09 WIFI_ONLY estop ignores ble latch`() {
        val result = resolveDriveEstop(
            mode = "WIFI_ONLY",
            wifiLatched = false,
            wifiReason = "NONE",
            bleLatched = true,
            usbLatched = true,
            usbReason = "USB_ESTOP",
        )
        assertFalse(result.latched)
    }
}
