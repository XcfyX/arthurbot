package dev.mibot.core.link

/**
 * The steering pad's transport gate, extracted from the Compose pane so the three-transport OR is a
 * pure function a unit test can pin down.
 *
 * It answers only "may a press start right now". It never grants motion: TAKEOVER, ARM and the
 * hardware gates stay the ESP's decision, and the press still has to pass the runtime's STOP
 * acknowledgement path before anything turns.
 *
 * A single-radio phone drops Wi-Fi traffic for several seconds during a background scan while the
 * BLE link keeps reporting. Health is therefore per transport: whichever link is fresh opens the
 * pad, and one quiet transport must never close the other one.
 */
object ControlPadGate {
    /**
     * Age at which a transport's last sample is no longer usable. Matches EspLinkPolicy's
     * telemetry line: only an upper bound, because a sample that arrived after the page's 250 ms
     * ticker sampled `now` has a negative age and is as fresh as it gets.
     */
    const val FRESH_MS = 2_000L

    data class Input(
        /** `EspControlMode.name`; strict modes pin the pad to one ESP transport. */
        val mode: String,
        val now: Long,
        val wifiConnected: Boolean = false,
        val wifiSession: Long = 0,
        val wifiReceivedAt: Long = 0,
        val bleConnected: Boolean = false,
        val bleFresh: Boolean = false,
        val bleEnabled: Boolean? = null,
        val bleFault: Boolean? = null,
        val usbConnected: Boolean = false,
        val usbEnabled: Boolean = false,
        val usbFault: Boolean = false,
        val usbReceivedAt: Long = 0,
    )

    data class Decision(val wifi: Boolean, val ble: Boolean, val usb: Boolean) {
        val enabled: Boolean get() = wifi || ble || usb
    }

    fun decide(input: Input): Decision {
        // Strict modes exclude the other transports; AUTO_BLE and WIFI_ONLY keep both networked links.
        val wifiSelectable = input.mode != "BLE_ONLY" && input.mode != "USB_ONLY"
        val bleSelectable = input.mode != "WIFI_ONLY" && input.mode != "USB_ONLY"
        val wifi = wifiSelectable && input.wifiConnected && input.wifiSession > 0 &&
            input.wifiReceivedAt > 0 && input.now - input.wifiReceivedAt <= FRESH_MS
        val ble = bleSelectable && input.bleConnected && input.bleFresh &&
            input.bleEnabled == true && input.bleFault == false
        val usb = input.mode == "USB_ONLY" && input.usbConnected && input.usbEnabled &&
            !input.usbFault && input.usbReceivedAt > 0 && input.now - input.usbReceivedAt <= FRESH_MS
        return Decision(wifi, ble, usb)
    }
}
