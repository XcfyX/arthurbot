package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-14 / B5-15: connection status is a transport fact, command readiness additionally needs
 * fresh telemetry, and the finite-goal limit matches the Host/ESP 384-character contract.
 */
class RemoteLinkSnapshotTest {

    @Test fun anOpenLanSocketIsConnectedEvenBeforeTheFirstTelemetryFrame() {
        val state = RemoteLinkSnapshot.project(
            lanOpen = true,
            lanTelemetryFresh = false,
            cloudOnline = false,
            cloudTelemetryFresh = false,
        )
        assertTrue(state.lanConnected)
        assertEquals("NONE", state.activeLink)
        assertFalse("no route may drive without a sample", state.telemetryFresh)
    }

    @Test fun freshLanTelemetryMakesLanTheOnlyUsableRoute() {
        val state = RemoteLinkSnapshot.project(true, true, false, false)
        assertEquals("LAN", state.activeLink)
        assertTrue(state.telemetryFresh)
    }

    @Test fun authenticatedCloudWithoutFreshDataIsOnlineButNotDrivable() {
        val state = RemoteLinkSnapshot.project(false, false, true, false)
        assertTrue(state.internetConnected)
        assertEquals("NONE", state.activeLink)
        assertFalse(state.telemetryFresh)
    }

    @Test fun freshCloudTelemetrySelectsInternet() {
        val state = RemoteLinkSnapshot.project(false, false, true, true)
        assertEquals("INTERNET", state.activeLink)
        assertTrue(state.telemetryFresh)
    }

    @Test fun nothingLiveSelectsNothing() {
        val state = RemoteLinkSnapshot.project(false, false, false, false)
        assertEquals("NONE", state.activeLink)
        assertFalse(state.lanConnected)
        assertFalse(state.internetConnected)
    }

    @Test fun finiteGoalLimitMatchesTheHostTransportContract() {
        assertEquals(384, RemoteCommandLimits.FINITE_GOAL_MAX)
        assertEquals(240, RemoteCommandLimits.TEXT_MAX)
    }
}
