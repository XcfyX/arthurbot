package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Route selection must not depend on video/HTTP probes or the age of a telemetry envelope. */
class RemoteControlRoutePolicyTest {
    @Test fun lanSocketRemainsPreferredWhenCloudIsAlsoOnline() {
        assertEquals("LAN", RemoteControlRoutePolicy.select(lanSocketOpen = true, internetAuthenticatedAndOnline = true))
    }

    @Test fun authenticatedCloudIsFallbackOnlyAfterLanSocketCloses() {
        assertEquals("INTERNET", RemoteControlRoutePolicy.select(lanSocketOpen = false, internetAuthenticatedAndOnline = true))
    }

    @Test fun noAuthenticatedControlTransportMeansNoDrive() {
        assertEquals("NONE", RemoteControlRoutePolicy.select(lanSocketOpen = false, internetAuthenticatedAndOnline = false))
    }

    @Test fun rejectedHoldStopsThePressButAcknowledgedHoldContinues() {
        // UNSUPPORTED is included: the policy refuses it too, and leaving it out let a regression
        // turn "this verb is not available" back into a live press without any test noticing.
        for (status in listOf("REJECTED", "NOT_DRIVER", "FAILED", "UNAUTHORIZED", "RATE_LIMITED", "UNSUPPORTED")) {
            assertTrue(status, RemoteHoldAckPolicy.isFailure(status))
        }
        for (status in listOf("DONE", "ACCEPTED")) {
            assertFalse(status, RemoteHoldAckPolicy.isFailure(status))
        }
    }

    @Test fun everyTransportCombinationSelectsExactlyOneRoute() {
        // The route is a live authenticated transport, so all four combinations are pinned. The test
        // this replaces named telemetry but only repeated one earlier assertion; a broken LAN-down
        // branch or an "INTERNET" fallback for an open socket would still have passed.
        assertEquals("LAN", RemoteControlRoutePolicy.select(true, true))
        assertEquals("LAN", RemoteControlRoutePolicy.select(true, false))
        assertEquals("INTERNET", RemoteControlRoutePolicy.select(false, true))
        assertEquals("NONE", RemoteControlRoutePolicy.select(false, false))
    }
}
