package dev.mibot.core

import dev.mibot.core.link.LinkAuthorization
import dev.mibot.core.link.LinkConnectionPolicy
import dev.mibot.core.link.LinkId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * D041 regression: BLE and Wi-Fi stay online in parallel, and neither transport may block, close or
 * downgrade the other. The old wiring refused a Wi-Fi connect while BLE was CONNECTING/CONNECTED, and
 * the foreground path restored only the first link that answered, so one transport could keep the
 * other off the air. These cases pin the corrected answers, including both connection orders.
 */
class LinkConnectionPolicyTest {
    private val wifi = LinkAuthorization(LinkId.WIFI, authorized = true)
    private val ble = LinkAuthorization(LinkId.BLE, authorized = true)

    @Test fun aConnectedBleNeverBlocksWifi() {
        assertTrue(LinkConnectionPolicy.mayConnect(LinkId.WIFI, wifi, otherLinkConnected = true),
            "BLE already online must not stop Wi-Fi from connecting")
        assertTrue(LinkConnectionPolicy.mayConnect(LinkId.WIFI, wifi, otherLinkConnected = false))
    }

    @Test fun aConnectedWifiNeverBlocksBle() {
        assertTrue(LinkConnectionPolicy.mayConnect(LinkId.BLE, ble, otherLinkConnected = true),
            "Wi-Fi already online must not stop the BLE GATT connection")
        assertTrue(LinkConnectionPolicy.mayConnect(LinkId.BLE, ble, otherLinkConnected = false))
    }

    @Test fun theConnectionAnswerDoesNotDependOnWhichLinkCameFirst() {
        // BLE first, then Wi-Fi.
        val bleFirst = listOf(
            LinkConnectionPolicy.mayConnect(LinkId.BLE, ble, otherLinkConnected = false),
            LinkConnectionPolicy.mayConnect(LinkId.WIFI, wifi, otherLinkConnected = true),
        )
        // Wi-Fi first, then BLE.
        val wifiFirst = listOf(
            LinkConnectionPolicy.mayConnect(LinkId.WIFI, wifi, otherLinkConnected = false),
            LinkConnectionPolicy.mayConnect(LinkId.BLE, ble, otherLinkConnected = true),
        )
        assertEquals(bleFirst, wifiFirst, "order must not change the answer")
        assertTrue(bleFirst.all { it }, "both orders must allow both links")
    }

    @Test fun bothAuthorisedLinksAreRestoredTogetherOnForeground() {
        assertEquals(setOf(LinkId.BLE, LinkId.WIFI),
            LinkConnectionPolicy.restorableOnForeground(listOf(wifi, ble)).toSet(),
            "a foreground return must restore every authorised link, not just the first one that answers")
    }

    @Test fun oneLinkFailingToRestoreLeavesTheOtherAuthorised() {
        val suppressedWifi = wifi.copy(restoreSuppressed = true)
        assertEquals(listOf(LinkId.BLE), LinkConnectionPolicy.restorableOnForeground(listOf(suppressedWifi, ble)))
        val suppressedBle = ble.copy(restoreSuppressed = true)
        assertEquals(listOf(LinkId.WIFI), LinkConnectionPolicy.restorableOnForeground(listOf(wifi, suppressedBle)))
    }

    @Test fun anUnauthorisedLinkIsNotOpenedButTheOtherStillIs() {
        val unauthorised = LinkAuthorization(LinkId.BLE, authorized = false)
        assertFalse(LinkConnectionPolicy.mayConnect(LinkId.BLE, unauthorised, otherLinkConnected = false))
        assertEquals(listOf(LinkId.WIFI), LinkConnectionPolicy.restorableOnForeground(listOf(wifi, unauthorised)))
    }

    @Test fun bothLinksCanBeOnlineAtTheSameTime() {
        assertEquals(setOf(LinkId.BLE, LinkId.WIFI), LinkConnectionPolicy.concurrentlyConnectable(listOf(wifi, ble)),
            "a parallel dual link means both transports may hold a connection at once")
    }

    @Test fun bleConnectingMustKeepReceivingRestoreWatchdogTicks() {
        assertTrue(LinkConnectionPolicy.bleRestoreProbeNeeded("CONNECTING"))
        assertTrue(LinkConnectionPolicy.bleRestoreProbeNeeded("DISCONNECTED"))
        assertTrue(LinkConnectionPolicy.bleRestoreProbeNeeded("ERROR"))
        assertFalse(LinkConnectionPolicy.bleRestoreProbeNeeded("CONNECTED"))
    }

    @Test fun noConnectionActionRequiresTheOtherLinkToBeDown() {
        assertFalse(LinkConnectionPolicy.requiresOtherLinkDown(LinkId.WIFI))
        assertFalse(LinkConnectionPolicy.requiresOtherLinkDown(LinkId.BLE))
    }
}
