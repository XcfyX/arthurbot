package dev.mibot.runtime.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EspHotspotSubnetTest {
    @Test fun hotspotSubnetDoesNotConfuseCellularOrOtherWifiIps() {
        val subnet = EspHotspotSubnet("192.168.137.1", 24)
        assertTrue(subnet.contains("192.168.137.183"))
        assertFalse(subnet.contains("192.168.1.183"))
        assertFalse(subnet.contains("100.87.136.10")) // Tailscale VPN
    }

    @Test fun apCandidateScanStaysInSubnetAndNeverScansGateway() {
        val subnet = EspHotspotSubnet("192.168.137.1", 24)
        val candidates = subnet.candidateAddresses()
        assertEquals(253, candidates.size)
        assertFalse(candidates.contains("192.168.137.1"))
        assertFalse(candidates.contains("192.168.137.0"))
        assertFalse(candidates.contains("192.168.137.255"))
        assertTrue(candidates.contains("192.168.137.183"))
    }

    @Test fun supportsSmallerTetherSubnetsWithoutEscapingThem() {
        val subnet = EspHotspotSubnet("172.20.10.5", 29)
        assertEquals(listOf("172.20.10.1", "172.20.10.2", "172.20.10.3",
            "172.20.10.4", "172.20.10.6"), subnet.candidateAddresses())
    }

    @Test fun refusesLargeNetworkSweeps() {
        assertTrue(EspHotspotSubnet("10.0.0.1", 16).candidateAddresses().isEmpty())
    }

    @Test fun staWlan0IsNeverMistakenForThePhonesHotspot() {
        val sta = setOf("wlan0")
        assertEquals(null, EspHotspotInterfacePolicy.select(listOf(
            HotspotInterfaceAddress("wlan0", isUp = true, isLoopback = false,
                address = "192.168.1.20", prefixLength = 24),
        ), sta))
    }

    @Test fun concurrentWlan1IsSelectedAsHotspotWhileWlan0RemainsTheSta() {
        val subnet = EspHotspotInterfacePolicy.select(listOf(
            HotspotInterfaceAddress("wlan0", isUp = true, isLoopback = false,
                address = "192.168.1.20", prefixLength = 24),
            HotspotInterfaceAddress("wlan1", isUp = true, isLoopback = false,
                address = "192.168.43.1", prefixLength = 24),
        ), setOf("wlan0"))
        assertEquals("192.168.43.1", subnet?.gateway)
        assertEquals(24, subnet?.prefixLength)
    }

    @Test fun unknownInterfaceNamesAreNotTreatedAsAHotspot() {
        assertEquals(null, EspHotspotInterfacePolicy.select(listOf(
            HotspotInterfaceAddress("eth0", isUp = true, isLoopback = false,
                address = "10.0.0.5", prefixLength = 24),
            HotspotInterfaceAddress("rmnet0", isUp = true, isLoopback = false,
                address = "100.87.136.10", prefixLength = 24),
        ), setOf("wlan0")))
        assertFalse(EspHotspotInterfacePolicy.isHotspotCandidate("eth0", setOf("wlan0")))
        assertFalse(EspHotspotInterfacePolicy.isHotspotCandidate("wlan0", setOf("wlan0")))
        assertTrue(EspHotspotInterfacePolicy.isHotspotCandidate("ap0", setOf("wlan0")))
    }
}
