package dev.mibot.runtime.remote

import dev.mibot.host.protocol.HostProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-20: `HostRemoteController.server` can be a loopback cloud bridge (port 0 -> ephemeral).
 * The LAN status panel must not present that as the advertised listener.
 */
class HostListenerPresenceTest {
    @Test fun onlyTheDefaultLanPortIsReportedAsTheService() {
        assertTrue(HostListenerPresence.isLanService(true, HostProtocol.DEFAULT_PORT))
        assertFalse(HostListenerPresence.isLanService(true, 38_421))
        assertFalse(HostListenerPresence.isLanService(false, HostProtocol.DEFAULT_PORT))
        assertFalse(HostListenerPresence.isLanService(true, -1))
    }
}
