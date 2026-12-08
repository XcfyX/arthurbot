package dev.mibot.core.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pad must stay usable through a Wi-Fi scan: the phone is single-radio, Wi-Fi ACKs stop for
 * several seconds while BLE STATUS keeps arriving. A quiet transport is not a dead press.
 */
class ControlPadGateTest {
    private fun autoBle(
        now: Long = 10_000,
        wifiConnected: Boolean = true, wifiReceivedAt: Long = 9_900,
        bleFresh: Boolean = true, bleEnabled: Boolean? = true, bleFault: Boolean? = false,
    ) = ControlPadGate.Input(
        mode = "AUTO_BLE", now = now,
        wifiConnected = wifiConnected, wifiSession = 7, wifiReceivedAt = wifiReceivedAt,
        bleConnected = true, bleFresh = bleFresh, bleEnabled = bleEnabled, bleFault = bleFault,
    )

    @Test fun wifiStaleButBleFreshStillOpensThePad() {
        // The 6.7 s scan gap: Wi-Fi's last sample is 6 s old, BLE's is ~0.8 s old.
        val gate = ControlPadGate.decide(autoBle(wifiReceivedAt = 4_000))
        assertFalse(gate.wifi)
        assertTrue(gate.ble)
        assertTrue(gate.enabled)
    }

    @Test fun bothStaleClosesThePad() {
        val gate = ControlPadGate.decide(autoBle(wifiReceivedAt = 4_000, bleFresh = false))
        assertFalse(gate.wifi)
        assertFalse(gate.ble)
        assertFalse(gate.enabled)
    }

    @Test fun bleStaleButWifiFreshStillOpensThePad() {
        val gate = ControlPadGate.decide(autoBle(bleFresh = false))
        assertTrue(gate.wifi)
        assertFalse(gate.ble)
        assertTrue(gate.enabled)
    }

    @Test fun aFaultyBleLinkAloneCannotOpenThePad() {
        // ESP reports a fault on BLE: the pad must not start a press on that link's word.
        assertFalse(ControlPadGate.decide(autoBle(bleFault = true)).ble)
        // Enabled is an explicit ESP fact; an unknown/absent flag never counts as healthy.
        assertFalse(ControlPadGate.decide(autoBle(bleEnabled = null)).ble)
        // Wi-Fi is still healthy in both cases, so the pad stays open through it.
        assertTrue(ControlPadGate.decide(autoBle(bleFault = true)).wifi)
    }

    @Test fun aSampleThatHasNotAgedYetIsFreshNotStale() {
        // The page's 250 ms ticker samples `now` before the next STATUS arrives, so age is negative.
        val gate = ControlPadGate.decide(autoBle(now = 10_000, wifiReceivedAt = 10_400))
        assertTrue(gate.wifi)
        assertTrue(gate.enabled)
    }

    @Test fun strictModesPinThePadToTheirOwnTransport() {
        // WIFI_ONLY keeps its existing behaviour: a stale Wi-Fi closes the pad even with fresh BLE.
        val wifiOnly = ControlPadGate.Input(
            mode = "WIFI_ONLY", now = 10_000,
            wifiConnected = true, wifiSession = 7, wifiReceivedAt = 4_000,
            bleConnected = true, bleFresh = true, bleEnabled = true, bleFault = false,
        )
        assertFalse(ControlPadGate.decide(wifiOnly).enabled)

        // BLE_ONLY ignores a fresh Wi-Fi.
        val bleOnly = ControlPadGate.Input(
            mode = "BLE_ONLY", now = 10_000,
            wifiConnected = true, wifiSession = 7, wifiReceivedAt = 9_900,
            bleConnected = true, bleFresh = false, bleEnabled = true, bleFault = false,
        )
        assertFalse(ControlPadGate.decide(bleOnly).enabled)
    }

    @Test fun usbOnlyNeedsAFreshHealthyUsbSample() {
        fun usb(connected: Boolean = true, enabled: Boolean = true,
                fault: Boolean = false, receivedAt: Long = 9_900) =
            ControlPadGate.decide(ControlPadGate.Input(
                mode = "USB_ONLY", now = 10_000,
                usbConnected = connected, usbEnabled = enabled,
                usbFault = fault, usbReceivedAt = receivedAt,
            ))
        assertTrue(usb().enabled)
        assertFalse(usb(receivedAt = 4_000).enabled)
        assertFalse(usb(fault = true).enabled)
        assertFalse(usb(connected = false).enabled)
        // No USB sample at all is not fresh just because the app started recently.
        assertFalse(usb(receivedAt = 0).enabled)
        // A healthy USB bench is the only transport USB_ONLY may use.
        val networked = ControlPadGate.Input(
            mode = "USB_ONLY", now = 10_000,
            wifiConnected = true, wifiSession = 7, wifiReceivedAt = 9_900,
            bleConnected = true, bleFresh = true, bleEnabled = true, bleFault = false,
        )
        assertFalse(ControlPadGate.decide(networked).enabled)
    }
}
