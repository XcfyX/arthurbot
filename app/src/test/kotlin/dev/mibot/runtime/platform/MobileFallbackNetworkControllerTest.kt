package dev.mibot.runtime.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobileFallbackNetworkControllerTest {

    @Test
    fun `B6a-06 esp on own hotspot never triggers 30s self shutdown`() {
        val observation = FallbackObservation(
            wifiAvailable = true,
            wifiValidated = false,
            espRoutedOverWifi = true,
            internetValidated = true,
            espWifiValidated = false,
            hotspotAuthorized = true,
            espOnOwnHotspot = true,
        )

        val action = MobileFallbackPolicy.decide(
            observation = observation,
            hotspotActive = true,
            homeStableForMs = MobileFallbackPolicy.HOME_STABILITY_MS * 2,
        )

        assertEquals(FallbackAction.KEEP_HOTSPOT, action)
    }

    @Test
    fun `B6a-06 genuine home wifi waits for 30s stability before stopping hotspot`() {
        val observation = FallbackObservation(
            wifiAvailable = true,
            wifiValidated = true,
            espRoutedOverWifi = true,
            internetValidated = true,
            espWifiValidated = true,
            hotspotAuthorized = true,
            espOnOwnHotspot = false,
        )

        assertEquals(
            FallbackAction.WAIT_FOR_HOME_STABILITY,
            MobileFallbackPolicy.decide(observation, hotspotActive = true, homeStableForMs = 15_000L),
        )
        assertEquals(
            FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(
                observation,
                hotspotActive = true,
                homeStableForMs = MobileFallbackPolicy.HOME_STABILITY_MS,
            ),
        )
    }

    @Test
    fun `B6a-19 root hotspot success leaves error null and sets waiting esp state`() {
        val base = MobileFallbackNetworkState(
            enabled = true,
            state = "HOTSPOT_STARTING",
            error = "HOTSPOT_MANUAL_REQUIRED:OLD",
        )

        val next = MobileFallbackNetworkPolicy.applyRootStartResult(
            current = base,
            started = true,
            closed = false,
            reason = "TETHERING_API_UNAVAILABLE",
        )

        assertEquals("HOTSPOT_STARTED_WAITING_ESP", next.state)
        assertNull(next.error)
    }

    @Test
    fun `B6a-19 root hotspot failure records structured error code`() {
        val base = MobileFallbackNetworkState(enabled = true, state = "HOTSPOT_STARTING")

        val next = MobileFallbackNetworkPolicy.applyRootStartResult(
            current = base,
            started = false,
            closed = false,
            reason = "TETHERING_FAILED_1",
        )

        assertEquals("HOTSPOT_MANUAL_REQUIRED", next.state)
        assertEquals("HOTSPOT_MANUAL_REQUIRED:TETHERING_FAILED_1", next.error)
    }

    @Test
    fun `B6a-06 root callback arriving after close or disable does not re-enter active state`() {
        val closedState = MobileFallbackNetworkPolicy.applyRootStartResult(
            current = MobileFallbackNetworkState(enabled = true, state = "CLOSED"),
            started = true,
            closed = true,
            reason = "TETHERING_API_UNAVAILABLE",
        )
        assertEquals("CLOSED", closedState.state)

        val disabledState = MobileFallbackNetworkPolicy.applyRootStartResult(
            current = MobileFallbackNetworkState(enabled = false, state = "DISABLED"),
            started = true,
            closed = false,
            reason = "TETHERING_API_UNAVAILABLE",
        )
        assertEquals("DISABLED", disabledState.state)
    }

    @Test
    fun `B6a-19 active hotspot clears manual required error`() {
        val cleared = MobileFallbackNetworkPolicy.sanitizeVisibleError(
            currentError = "HOTSPOT_MANUAL_REQUIRED:TETHERING_API_UNAVAILABLE",
            hotspotActive = true,
            wifiValidated = false,
            cellularValidated = false,
        )
        assertNull(cleared)
    }
}
