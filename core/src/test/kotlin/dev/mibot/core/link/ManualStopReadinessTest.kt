package dev.mibot.core.link

import kotlin.test.*
import org.junit.Test

/**
 * B1-05: the manual pad may only authorize a press after every connected link confirmed its own stop.
 *
 * "Sent" is not "confirmed", and a confirmation on one transport does not cover the other one.
 */
class ManualStopReadinessTest {

    @Test fun wifiNeedsItsOwnAcknowledgement() {
        assertTrue(ManualStopReadiness.wifiConfirmed("ESP_ACK_STOP", estopLatched = null))
        assertTrue(ManualStopReadiness.wifiConfirmed("HTTP_ACK_STOP", estopLatched = null))
        assertTrue(ManualStopReadiness.wifiConfirmed("ESP_ACK_ESTOP", estopLatched = false),
            "an unlatched ESTOP is a stop too")
        assertFalse(ManualStopReadiness.wifiConfirmed("ESP_ACK_ESTOP", estopLatched = true),
            "a latched board is not ready for a fresh manual press")
        for (request in listOf("NOT_SENT", "SENT_NOT_ACKNOWLEDGED", "TIMEOUT_UNKNOWN", "STOP_REJECTED")) {
            assertFalse(ManualStopReadiness.wifiConfirmed(request, estopLatched = null), request)
        }
    }

    @Test fun bleNeedsAValidatedCommandReply() {
        assertTrue(ManualStopReadiness.bleConfirmed("ACK_ACCEPTED", estopLatched = null))
        assertFalse(ManualStopReadiness.bleConfirmed("ACK_ACCEPTED", estopLatched = true))
        for (request in listOf(
            "NOT_SENT", "SENDING", "SENT_UNCONFIRMED", "ACK_UNCONFIRMED_OR_REJECTED", "UNCONFIRMED_DISCONNECTED",
        )) {
            assertFalse(ManualStopReadiness.bleConfirmed(request, estopLatched = null), request)
        }
    }

    @Test fun usbUsesTheClientsOwnFlag() {
        assertTrue(ManualStopReadiness.usbConfirmed(true))
        assertFalse(ManualStopReadiness.usbConfirmed(false))
    }

    @Test fun anUnconfirmedLinkedTransportBlocksThePressEvenIfTheOtherOneIsConfirmed() {
        // AUTO_BLE (the default) allows both transports to be selected. A confirmed Wi-Fi STOP must
        // not authorize a press while BLE is connected but only sent its STOP.
        assertFalse(
            ManualStopReadiness.authorized(
                mode = "AUTO_BLE",
                wifiConnected = true, wifiReady = true,
                bleConnected = true, bleReady = false,
                usbReady = false,
            ),
            "Wi-Fi's confirmation does not cover BLE's unconfirmed STOP",
        )
        // ... and the reverse.
        assertFalse(
            ManualStopReadiness.authorized(
                mode = "AUTO_BLE",
                wifiConnected = true, wifiReady = false,
                bleConnected = true, bleReady = true,
                usbReady = false,
            ),
            "BLE's confirmation does not cover Wi-Fi's unconfirmed STOP",
        )
    }

    @Test fun aDisconnectedTransportIsIgnoredButAtLeastOneMustBeConnected() {
        assertTrue(
            ManualStopReadiness.authorized("AUTO_BLE", true, true, false, false, false),
            "a disconnected BLE cannot carry motion and does not need to confirm",
        )
        assertTrue(ManualStopReadiness.authorized("AUTO_BLE", false, false, true, true, false))
        assertFalse(ManualStopReadiness.authorized("AUTO_BLE", false, false, false, false, false),
            "a press without a control link is not a press")
    }

    @Test fun strictModesOnlyUseTheirOwnTransport() {
        assertTrue(ManualStopReadiness.authorized("WIFI_ONLY", true, true, true, false, false))
        assertFalse(ManualStopReadiness.authorized("WIFI_ONLY", false, false, true, true, false))
        assertFalse(ManualStopReadiness.authorized("BLE_ONLY", true, true, true, false, false))
        assertTrue(ManualStopReadiness.authorized("BLE_ONLY", false, false, true, true, false))
        assertFalse(ManualStopReadiness.authorized("USB_ONLY", true, true, true, true, false))
        assertTrue(ManualStopReadiness.authorized("USB_ONLY", false, false, false, false, true))
    }
}
