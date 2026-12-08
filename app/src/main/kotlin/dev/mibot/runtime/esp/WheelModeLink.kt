package dev.mibot.runtime.esp

import dev.mibot.runtime.esp.ble.EspBleState

/**
 * Transport-neutral projection of the wheel mode for the console.
 *
 * The panel may *set* a mask through any command channel the operator currently has (D041). It may
 * only *show* a mask a link actually reported: a missing telemetry field leaves the mode unknown and
 * the next receipt/STATUS fills it in. No mask is reconstructed from the value the user asked for.
 *
 * Kept free of Compose/Android types so the host JVM tests can pin the gate directly.
 */
data class WheelModeState(
    /** "WIFI", "BLE" or "NONE": the link the next WHEELMASK frame would use. */
    val link: String = "NONE",
    val commandReachable: Boolean = false,
    val mask: Int = 0,
    val maskKnown: Boolean = false,
    val degraded: Boolean = false,
    val autoSuspect: Int = 0,
    /** Four entries or empty; empty means the selected link does not report the speed-layer field. */
    val wheelDisabled: List<Boolean> = emptyList(),
    val manualPwmCeiling: Int = 255,
    /** Last WHEELMASK receipt on the selected link. */
    val receipt: String = "NOT_SENT",
)

/**
 * Pure-Kotlin snapshot of USB STATUS wheel-mode fields so [WheelModeLink] stays free of
 * Android/JSON types and remains directly testable on the host JVM.
 */
data class UsbWheelModeSnapshot(
    val connected: Boolean = false,
    val fresh: Boolean = false,
    val wheelMask: Int = 0,
    val wheelMaskKnown: Boolean = false,
    val degraded: Boolean = false,
    val autoSuspect: Int = 0,
    val wheelDisabled: List<Boolean> = emptyList(),
    val manualPwmCeiling: Int = 255,
)

object WheelModeLink {
    /**
     * Choose the command channel and read the mode from that same link.
     *
     * @param activeLink the dual-link controller's current motion link ("WIFI"/"BLE"/"NONE"/"USB").
     * @param wifiFresh whether the Wi-Fi STATUS sample is fresh; a socket that is merely open is not
     *   a command channel, or a dead Wi-Fi link would keep Windows-style UI enabled while BLE is the
     *   only live transport.
     * @param mode strict transport boundary from [EspControlMode]; strict modes never cross-read
     *   other transports.
     */
    fun resolve(
        activeLink: String,
        wifi: EspWifiState,
        wifiFresh: Boolean,
        ble: EspBleState,
        mode: String = EspControlMode.AUTO_BLE.name,
        usb: UsbWheelModeSnapshot? = null,
    ): WheelModeState {
        if (mode == EspControlMode.USB_ONLY.name) {
            if (usb == null || !usb.connected || !usb.fresh) return WheelModeState()
            return WheelModeState(
                link = "NONE",
                commandReachable = false,
                mask = DegradedWheels.sanitize(usb.wheelMask),
                maskKnown = usb.wheelMaskKnown,
                degraded = DegradedWheels.isDegraded(usb.degraded, usb.wheelMask, usb.wheelMaskKnown),
                autoSuspect = DegradedWheels.sanitize(usb.autoSuspect),
                wheelDisabled = usb.wheelDisabled.takeIf { it.size == 4 } ?: emptyList(),
                manualPwmCeiling = DegradedWheels.speedCeiling(usb.manualPwmCeiling),
                receipt = "NOT_SENT",
            )
        }
        val wifiAllowed = mode != EspControlMode.BLE_ONLY.name
        val bleAllowed = mode != EspControlMode.WIFI_ONLY.name
        val wifiReady = wifiAllowed && wifi.connection == "CONNECTED" && wifi.session > 0 && wifiFresh
        // A CONNECTED GATT link has already completed SESSION authentication, so it can carry a W1
        // frame even before the first STATUS sample arrives. Mask *knowledge* still needs telemetry.
        val bleReady = bleAllowed && ble.connection == "CONNECTED"
        val link = when {
            activeLink == "BLE" && bleReady -> "BLE"
            activeLink == "WIFI" && wifiReady -> "WIFI"
            wifiReady -> "WIFI"
            bleReady -> "BLE"
            else -> "NONE"
        }
        return when (link) {
            "WIFI" -> WheelModeState(
                link = "WIFI", commandReachable = true,
                mask = DegradedWheels.sanitize(wifi.wheelMask),
                maskKnown = wifi.wheelMaskKnown,
                degraded = DegradedWheels.isDegraded(wifi.degraded, wifi.wheelMask, wifi.wheelMaskKnown),
                autoSuspect = DegradedWheels.sanitize(wifi.autoSuspect),
                wheelDisabled = wifi.wheelDisabled,
                manualPwmCeiling = DegradedWheels.speedCeiling(wifi.manualPwmCeiling),
                receipt = wifi.wheelModeResult,
            )
            "BLE" -> {
                val status = ble.telemetry
                val reported = status?.wheelMask
                WheelModeState(
                    link = "BLE", commandReachable = true,
                    mask = DegradedWheels.sanitize(reported ?: 0),
                    maskKnown = reported != null,
                    degraded = DegradedWheels.isDegraded(
                        status?.degraded == true, reported ?: 0, reported != null),
                    autoSuspect = DegradedWheels.sanitize(status?.autoSuspect ?: 0),
                    // BLE STATUS has no speed-layer array yet; empty is "not reported", not "none".
                    wheelDisabled = emptyList(),
                    manualPwmCeiling = DegradedWheels.speedCeiling(status?.manualPwmCeiling ?: 255),
                    receipt = ble.wheelModeResult,
                )
            }
            else -> WheelModeState()
        }
    }
}
