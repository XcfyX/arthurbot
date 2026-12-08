package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The BLE status sample's `source`/`ownerSession`, as the console sees it.
 *
 * Each case is a state the firmware can actually report, and the assertion is what
 * `AppHostBridge.espTelemetry()` puts in the frame. Two of these would pass a simpler
 * "does this app own motion?" test and still be wrong: a foreign owner carries a session number the
 * console needs, and a lost session must not be published as ours just because the firmware's sample
 * has not caught up yet.
 */
class EspOwnerTest {

    @Test
    fun `the firmware naming this link publishes our session while we hold it`() {
        assertEquals(EspOwner("BLE", 7), espOwner(source = 1, session = 7, reportedOwnerSession = 7, motionOwned = true))
    }

    @Test
    fun `a lost session is not republished as ours`() {
        // The window right after CONTROL_SESSION_LOST: the firmware's sample still names session 7,
        // but this app has already cleared motionOwned, so the controller sees no owner.
        assertEquals(EspOwner("BLE", null), espOwner(source = 1, session = 7, reportedOwnerSession = 7, motionOwned = false))
    }

    @Test
    fun `a session the firmware did not name is not claimed`() {
        assertEquals(EspOwner("BLE", null), espOwner(source = 1, session = 7, reportedOwnerSession = 9, motionOwned = true))
        assertEquals(EspOwner("BLE", null), espOwner(source = 1, session = 7, reportedOwnerSession = null, motionOwned = true))
        assertEquals(EspOwner("BLE", null), espOwner(source = 1, session = 0, reportedOwnerSession = 0, motionOwned = true))
    }

    @Test
    fun `a foreign owner keeps the session the firmware reported`() {
        assertEquals(EspOwner("WIFI", 4), espOwner(source = 2, session = 7, reportedOwnerSession = 4, motionOwned = true))
        assertEquals(EspOwner("USB", 4), espOwner(source = 3, session = 7, reportedOwnerSession = 4, motionOwned = true))
        // motionOwned is about this app's BLE session; it says nothing about another link's owner.
        assertEquals(EspOwner("WIFI", 4), espOwner(source = 2, session = 7, reportedOwnerSession = 4, motionOwned = false))
    }

    @Test
    fun `a foreign owner with no session number publishes none`() {
        assertNull(espOwner(source = 2, session = 7, reportedOwnerSession = null, motionOwned = true).ownerSession)
        assertNull(espOwner(source = 2, session = 7, reportedOwnerSession = 0, motionOwned = true).ownerSession)
    }

    @Test
    fun `nobody owning motion has no session and is not a foreign owner`() {
        assertEquals(EspOwner("NONE", null), espOwner(source = 0, session = 7, reportedOwnerSession = null, motionOwned = true))
        // A code this protocol version does not define: not "someone else owns it", but no owner.
        assertEquals(EspOwner("NONE", null), espOwner(source = 4, session = 7, reportedOwnerSession = 3, motionOwned = true))
    }
}
