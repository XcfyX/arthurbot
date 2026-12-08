package dev.mibot.runtime.ui

import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiBotConsoleV1LogicTest {

    @Test
    fun `B6a-08 telemetry expires once periodic clock passes freshness budget`() {
        assertFalse(isTelemetryFresh(receivedAtMs = 0L, nowMs = 1_000L, maxAgeMs = 2_000L))
        // 周期时钟略落后于新到包（250ms 节拍抖动）不应误判过期
        assertTrue(isTelemetryFresh(receivedAtMs = 5_200L, nowMs = 5_000L, maxAgeMs = 2_000L))
        assertTrue(isTelemetryFresh(receivedAtMs = 5_000L, nowMs = 7_000L, maxAgeMs = 2_000L))
        // 断流超过窗口必须翻为过期
        assertFalse(isTelemetryFresh(receivedAtMs = 5_000L, nowMs = 7_001L, maxAgeMs = 2_000L))
    }

    @Test
    fun `B6a-09 USB_ONLY and BLE_ONLY never cross read other transports`() {
        assertEquals(
            ObservationSource.USB,
            selectObservationSource("USB_ONLY", usbFresh = true, wifiFresh = true, bleFresh = true),
        )
        assertEquals(
            ObservationSource.NONE,
            selectObservationSource("USB_ONLY", usbFresh = false, wifiFresh = true, bleFresh = true),
        )
        assertEquals(
            ObservationSource.BLE,
            selectObservationSource("BLE_ONLY", usbFresh = true, wifiFresh = true, bleFresh = true),
        )
        assertEquals(
            ObservationSource.NONE,
            selectObservationSource("BLE_ONLY", usbFresh = true, wifiFresh = true, bleFresh = false),
        )
        assertEquals(
            ObservationSource.WIFI,
            selectObservationSource("WIFI_ONLY", usbFresh = true, wifiFresh = true, bleFresh = true),
        )
        assertEquals(
            ObservationSource.NONE,
            selectObservationSource("WIFI_ONLY", usbFresh = true, wifiFresh = false, bleFresh = true),
        )
        assertEquals(
            ObservationSource.WIFI,
            selectObservationSource("AUTO_BLE", usbFresh = true, wifiFresh = true, bleFresh = true),
        )
        assertEquals(
            ObservationSource.BLE,
            selectObservationSource("AUTO_BLE", usbFresh = true, wifiFresh = false, bleFresh = true),
        )
    }

    @Test
    fun `B6a-16 gimbal zero point is refused while rotating and allowed otherwise`() {
        assertFalse(canSetGimbalZero(PhilipsGimbalController.State.ROTATING))
        assertTrue(canSetGimbalZero(PhilipsGimbalController.State.READY))
        assertTrue(canSetGimbalZero(PhilipsGimbalController.State.DONE))
        assertTrue(canSetGimbalZero(PhilipsGimbalController.State.DISCONNECTED))
    }

    @Test
    fun `B6a-18 external activity launcher catches failures and falls back cleanly`() {
        val tried = mutableListOf<String>()
        val ok = tryLaunchExternal("tether", "wireless") { target ->
            tried += target
            if (target == "tether") throw IllegalStateException("ActivityNotFound")
        }
        assertTrue(ok)
        assertEquals(listOf("tether", "wireless"), tried)

        val bothFailed = tryLaunchExternal("browser") {
            throw IllegalStateException("ActivityNotFound")
        }
        assertFalse(bothFailed)
    }
}
