package dev.mibot.core.link

/**
 * The stop-confirmation gate for the on-device manual pad.
 *
 * A fresh press may only authorise motion after the STOP that latched the runtime has been confirmed.
 * Confirmation is per link: `NOT_SENT` or `SENDING` is a request, not evidence. In `AUTO_BLE` both
 * networked transports are selectable, so a confirmed Wi-Fi STOP must not cover an unconfirmed BLE
 * STOP (or the reverse): each connected participant has to confirm its own stop.
 *
 * This object only decides "may the pad issue its session-level authorization". It never grants
 * motion: TAKEOVER/ARM, the lease, the firmware stop counter and the ESP's own gates remain the
 * authority.
 */
object ManualStopReadiness {
    /** Direct Wi-Fi: only a firmware/HTTP acknowledgement is a confirmed stop. */
    fun wifiConfirmed(stopAck: String, estopLatched: Boolean?): Boolean =
        stopAck == "ESP_ACK_STOP" || stopAck == "HTTP_ACK_STOP" ||
            (stopAck == "ESP_ACK_ESTOP" && estopLatched == false)

    /** BLE: only a validated command reply is a confirmed stop. A sent frame is not one. */
    fun bleConfirmed(stopResult: String, estopLatched: Boolean?): Boolean =
        stopResult == "ACK_ACCEPTED" && estopLatched != true

    /** USB bench: the client's own stop acknowledgement flag. */
    fun usbConfirmed(stopAck: Boolean): Boolean = stopAck

    /**
     * Strict modes use only their own transport. `AUTO_BLE` requires every **connected** participant
     * to have confirmed its stop; a disconnected transport cannot carry motion, so it is ignored.
     * At least one connected participant is required because a press without a control link is not
     * a press.
     */
    fun authorized(
        mode: String,
        wifiConnected: Boolean,
        wifiReady: Boolean,
        bleConnected: Boolean,
        bleReady: Boolean,
        usbReady: Boolean,
    ): Boolean = when (mode) {
        "USB_ONLY" -> usbReady
        "BLE_ONLY" -> bleReady
        "WIFI_ONLY" -> wifiReady
        else -> (wifiConnected || bleConnected) &&
            (!wifiConnected || wifiReady) && (!bleConnected || bleReady)
    }
}
