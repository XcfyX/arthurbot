package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B5-17: LAN MJPEG is preferred while it is healthy, the internet WebRTC route is used during
 * LAN cooldown, and repeated LAN failures back off instead of retrying every 10 s forever.
 */
class RemoteVideoRoutePolicyTest {
    @Test fun noRequestMeansNoVideoTransport() {
        assertEquals("NONE", RemoteVideoRoutePolicy.select(false, true, false, true))
    }

    @Test fun healthyLanWinsOverInternet() {
        assertEquals("LAN", RemoteVideoRoutePolicy.select(true, true, false, true))
    }

    @Test fun internetIsUsedWhileLanCoolsDown() {
        assertEquals("INTERNET", RemoteVideoRoutePolicy.select(true, true, true, true))
    }

    @Test fun noRouteWhenNeitherPathIsReady() {
        assertEquals("NONE", RemoteVideoRoutePolicy.select(true, false, false, false))
        assertEquals("NONE", RemoteVideoRoutePolicy.select(true, true, true, false))
    }

    @Test fun lanRetryBackoffDoublesAndCaps() {
        assertEquals(0L, RemoteVideoRoutePolicy.cooldownMs(0))
        assertEquals(10_000L, RemoteVideoRoutePolicy.cooldownMs(1))
        assertEquals(20_000L, RemoteVideoRoutePolicy.cooldownMs(2))
        assertEquals(40_000L, RemoteVideoRoutePolicy.cooldownMs(3))
        assertEquals(60_000L, RemoteVideoRoutePolicy.cooldownMs(4))
        assertEquals(60_000L, RemoteVideoRoutePolicy.cooldownMs(20))
    }
}
