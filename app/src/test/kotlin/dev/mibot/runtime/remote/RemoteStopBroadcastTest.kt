package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B5d-01: an emergency STOP must leave the console on every live route.
 *
 * The bug was an early return after the first successful `send(preferred, STOP)`. A stale LAN socket
 * can accept a write while the internet route is the only path that actually reaches Mi9, and then
 * the other route never hears the stop. These assertions fail if the broadcast is narrowed back to
 * "preferred first, alternate only on failure".
 */
class RemoteStopBroadcastTest {

    @Test
    fun bothAuthenticatedRoutesReceiveStopEvenWhenOneIsPreferred() {
        assertEquals(listOf("LAN", "INTERNET"), RemoteStopBroadcast.routes(true, true, "LAN"))
        assertEquals(listOf("LAN", "INTERNET"), RemoteStopBroadcast.routes(true, true, "INTERNET"))
    }

    @Test
    fun aSingleLiveRouteIsStillStopped() {
        assertEquals(listOf("LAN"), RemoteStopBroadcast.routes(true, false, "LAN"))
        assertEquals(listOf("INTERNET"), RemoteStopBroadcast.routes(false, true, "INTERNET"))
    }

    /**
     * B5-13 regression: STOP delivery is decided by live sockets, not by the possibly stale
     * `activeLink` shown in UI state. Both live routes must be present even when the preferred
     * route is NONE.
     */
    @Test
    fun liveRoutesAreNotNarrowedByAStalePreferredRoute() {
        assertEquals(listOf("LAN", "INTERNET"), RemoteStopBroadcast.routes(true, true, "NONE"))
        assertEquals(listOf("LAN"), RemoteStopBroadcast.routes(true, false, "NONE"))
        assertEquals(listOf("INTERNET"), RemoteStopBroadcast.routes(false, true, "LAN"))
    }

    @Test
    fun withNothingLiveTheOldBestEffortOrderIsKeptRatherThanDoingNothing() {
        // No route is live, but the operator still pressed STOP: try the last known route and the
        // alternate instead of returning silently. Sending may still fail; that is reported.
        assertEquals(listOf("LAN", "INTERNET"),
            RemoteStopBroadcast.routes(false, false, "LAN"))
        assertEquals(listOf("INTERNET", "LAN"),
            RemoteStopBroadcast.routes(false, false, "INTERNET"))
        assertEquals(listOf("LAN", "INTERNET"),
            RemoteStopBroadcast.routes(false, false, "NONE"))
    }
}
