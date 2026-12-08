package dev.mibot.runtime.platform

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileFallbackPolicyTest {
    @Test fun localWifiWithValidatedCapabilityIsNotTreatedAsInternetEgress() {
        assertEquals(false, MobileFallbackNetworkPolicy.isValidatedInternet(hasInternet = false, validated = true))
        assertEquals(false, MobileFallbackNetworkPolicy.isValidatedInternet(hasInternet = true, validated = false))
        assertEquals(true, MobileFallbackNetworkPolicy.isValidatedInternet(hasInternet = true, validated = true))
    }

    @Test fun staleHotspotCallbacksCannotMutateCurrentFallbackState() {
        assertEquals(true, MobileFallbackNetworkPolicy.acceptHotspotCallback(4, 4, true, false))
        assertEquals(false, MobileFallbackNetworkPolicy.acceptHotspotCallback(3, 4, true, false))
        assertEquals(false, MobileFallbackNetworkPolicy.acceptHotspotCallback(4, 4, false, false))
        assertEquals(false, MobileFallbackNetworkPolicy.acceptHotspotCallback(4, 4, true, true))
    }

    @Test fun staApConcurrencyCapabilityPreservesUnknownFalseAndTrue() {
        assertEquals(null, MobileFallbackNetworkPolicy.staApConcurrencySupported(29) {
            error("API unavailable")
        })
        assertEquals(false, MobileFallbackNetworkPolicy.staApConcurrencySupported(30) { false })
        assertEquals(true, MobileFallbackNetworkPolicy.staApConcurrencySupported(37) { true })
        assertEquals(null, MobileFallbackNetworkPolicy.staApConcurrencySupported(37) {
            throw SecurityException("capability query unavailable")
        })
    }

    @Test fun staConcurrencyCapabilityPreservesUnknownFalseAndTrue() {
        assertEquals(null, MobileFallbackNetworkPolicy.staConcurrencyForLocalOnlyConnectionsSupported(30) {
            error("API unavailable")
        })
        assertEquals(false, MobileFallbackNetworkPolicy.staConcurrencyForLocalOnlyConnectionsSupported(31) { false })
        assertEquals(true, MobileFallbackNetworkPolicy.staConcurrencyForLocalOnlyConnectionsSupported(37) { true })
        assertEquals(null, MobileFallbackNetworkPolicy.staConcurrencyForLocalOnlyConnectionsSupported(37) {
            throw SecurityException("capability query unavailable")
        })
    }

    @Test fun espRouteUsesMostSpecificMatchAndRejectsAmbiguity() {
        assertEquals(1, EspWifiRoutePolicy.chooseUniqueBestPrefix(listOf(0, 24, 8)))
        assertEquals(null, EspWifiRoutePolicy.chooseUniqueBestPrefix(listOf(null, null)))
        assertEquals(null, EspWifiRoutePolicy.chooseUniqueBestPrefix(listOf(24, 24)))
        assertEquals(0, EspWifiRoutePolicy.chooseUniqueBestPrefix(listOf(32)))
    }

    @Test fun domainEndpointFallsBackToTheOnlyDirectLocalWifiNetwork() {
        val choice = EspWifiRoutePolicy.selectRoute(
            espAddress = null,
            hotspotSubnet = null,
            routeMatchPrefixes = listOf(null),
            candidates = listOf(WifiRouteCandidate("wlan0", validated = false)),
        )
        assertEquals(EspRouteKind.FALLBACK_LAN, choice.kind)
        assertEquals(0, choice.index)
    }

    @Test fun ambiguousUnvalidatedWifiNetworksAreNeverGuessed() {
        val choice = EspWifiRoutePolicy.selectRoute(
            espAddress = null,
            hotspotSubnet = null,
            routeMatchPrefixes = listOf(null, null),
            candidates = listOf(
                WifiRouteCandidate("wlan0", validated = false),
                WifiRouteCandidate("wlan1", validated = false),
            ),
        )
        assertEquals(EspRouteChoice.NONE, choice)
    }

    @Test fun staleIpWithoutRouteFallsBackToTheUniqueUnvalidatedNetwork() {
        val choice = EspWifiRoutePolicy.selectRoute(
            espAddress = InetAddress.getByName("192.168.1.50"),
            hotspotSubnet = null,
            routeMatchPrefixes = listOf(null, null),
            candidates = listOf(
                WifiRouteCandidate("wlan0", validated = true),
                WifiRouteCandidate("wlan1", validated = false),
            ),
        )
        assertEquals(EspRouteKind.FALLBACK_LAN, choice.kind)
        assertEquals(1, choice.index)
    }

    @Test fun staleIpWithOneWifiNetworkUsesItEvenWhenValidated() {
        val choice = EspWifiRoutePolicy.selectRoute(
            espAddress = InetAddress.getByName("192.168.1.50"),
            hotspotSubnet = null,
            routeMatchPrefixes = listOf(null),
            candidates = listOf(WifiRouteCandidate("wlan0", validated = true)),
        )
        assertEquals(EspRouteKind.FALLBACK_LAN, choice.kind)
        assertEquals(0, choice.index)
    }

    @Test fun exactRouteMatchWinsOverTheFallback() {
        val choice = EspWifiRoutePolicy.selectRoute(
            espAddress = InetAddress.getByName("192.168.1.50"),
            hotspotSubnet = null,
            routeMatchPrefixes = listOf(24, null),
            candidates = listOf(
                WifiRouteCandidate("wlan0", validated = true),
                WifiRouteCandidate("wlan1", validated = false),
            ),
        )
        assertEquals(EspRouteKind.ROUTE, choice.kind)
        assertEquals(0, choice.index)
    }

    @Test fun ourOwnHotspotKeepsTheLocalSubnetRouteInsteadOfBindingItsNetwork() {
        val ownHotspot = EspHotspotSubnet("192.168.43.1", 24)
        val domainChoice = EspWifiRoutePolicy.selectRoute(
            espAddress = null,
            hotspotSubnet = ownHotspot,
            routeMatchPrefixes = listOf(null),
            candidates = listOf(WifiRouteCandidate("wlan0", validated = false)),
        )
        assertEquals(EspRouteKind.HOTSPOT, domainChoice.kind)
        assertEquals(null, domainChoice.index)
        val insideChoice = EspWifiRoutePolicy.selectRoute(
            espAddress = InetAddress.getByName("192.168.43.88"),
            hotspotSubnet = ownHotspot,
            routeMatchPrefixes = listOf(null),
            candidates = listOf(WifiRouteCandidate("wlan0", validated = false)),
        )
        assertEquals(EspRouteKind.HOTSPOT, insideChoice.kind)
    }

    @Test fun cellularIsRequestedOnlyForEnabledFallbackWithoutValidatedWifi() {
        assertEquals(false, MobileFallbackNetworkPolicy.shouldRequestCellular(false, false))
        assertEquals(false, MobileFallbackNetworkPolicy.shouldRequestCellular(true, true))
        assertEquals(true, MobileFallbackNetworkPolicy.shouldRequestCellular(true, false))
    }

    @Test fun remoteCloudPrefersWifiThenCellularAndFallsBackToPlatformDefault() {
        assertEquals(CloudEgressPath.WIFI, MobileFallbackNetworkPolicy.cloudEgress(true, true))
        assertEquals(CloudEgressPath.WIFI, MobileFallbackNetworkPolicy.cloudEgress(true, false))
        assertEquals(CloudEgressPath.CELLULAR, MobileFallbackNetworkPolicy.cloudEgress(false, true))
        assertEquals(CloudEgressPath.PLATFORM_DEFAULT, MobileFallbackNetworkPolicy.cloudEgress(false, false))
    }

    @Test fun validatedHomeWifiWithEspLinkDoesNotStartFallback() {
        assertEquals(
            FallbackAction.KEEP_HOME_WIFI,
            MobileFallbackPolicy.decide(FallbackObservation(true, true, true), false, 0),
        )
    }

    @Test fun lanRouteAndCellularCloudEgressAreIndependentWhenReleasingHotspot() {
        assertEquals(
            FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(
                FallbackObservation(true, false, true, internetValidated = true, espWifiValidated = false),
                true, 60_000,
            ),
        )
    }

    @Test fun lanOnlyEspWifiKeepsLocalPathWhileCellularCarriesCloudTraffic() {
        val lanOnly = FallbackObservation(
            wifiAvailable = true,
            wifiValidated = false,
            espRoutedOverWifi = true,
            internetValidated = false,
            espWifiValidated = false,
        )
        assertEquals(FallbackAction.STOP_HOTSPOT, MobileFallbackPolicy.decide(lanOnly, true, 60_000))
        assertEquals(CloudEgressPath.CELLULAR, MobileFallbackNetworkPolicy.cloudEgress(
            wifiValidated = lanOnly.wifiValidated, cellularValidated = true,
        ))
    }

    @Test fun unknownOrDisconnectedEspWithWifiTransportNeverStartsPhoneHotspot() {
        assertEquals(FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(FallbackObservation(true, false, null), false, 0))
        assertEquals(FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(FallbackObservation(true, false, false), false, 0))
    }

    @Test fun stableEspWifiRouteReleasesFallbackHotspotEvenWithoutInternet() {
        assertEquals(FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(FallbackObservation(true, false, true), true, 60_000))
        assertEquals(FallbackAction.KEEP_HOTSPOT,
            MobileFallbackPolicy.decide(FallbackObservation(true, true, null), true, 60_000))
        assertEquals(FallbackAction.WAIT_FOR_HOME_STABILITY,
            MobileFallbackPolicy.decide(FallbackObservation(true, true, true, internetValidated = true, espWifiValidated = true), true, 0))
    }

    @Test fun missingWifiStartsHotspotEvenIfCellularInternetExists() {
        assertEquals(
            FallbackAction.START_HOTSPOT,
            MobileFallbackPolicy.decide(FallbackObservation(false, false, false), false, 0),
        )
    }

    @Test fun restoredHomeLinkStopsFallbackOnlyAfterStableWindow() {
        val home = FallbackObservation(true, true, true, internetValidated = true, espWifiValidated = true)
        assertEquals(FallbackAction.WAIT_FOR_HOME_STABILITY,
            MobileFallbackPolicy.decide(home, true, MobileFallbackPolicy.HOME_STABILITY_MS - 1))
        assertEquals(FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(home, true, MobileFallbackPolicy.HOME_STABILITY_MS))
    }

    @Test fun unknownNetworkStateWaitsInsteadOfStartingHotspot() {
        assertEquals(FallbackAction.WAIT_FOR_NETWORK,
            MobileFallbackPolicy.decide(FallbackObservation(null, false, null), false, 0))
    }

    @Test fun lanOnlyHomeKeepsEspStaAndUsesCellularForCloudWithoutStartingHotspot() {
        val lanOnly = FallbackObservation(true, false, true, hotspotAuthorized = true)
        assertEquals(FallbackAction.KEEP_HOME_WIFI, MobileFallbackPolicy.decide(lanOnly, false, 0))
        assertEquals(CloudEgressPath.CELLULAR, MobileFallbackNetworkPolicy.cloudEgress(false, true))
    }

    @Test fun hotspotIsRequestedOnlyAfterWifiAbsenceIsKnownAndAuthorized() {
        assertEquals(FallbackAction.WAIT_FOR_NETWORK, MobileFallbackPolicy.decide(
            FallbackObservation(null, false, null, hotspotAuthorized = true), false, 0))
        assertEquals(FallbackAction.START_HOTSPOT, MobileFallbackPolicy.decide(
            FallbackObservation(false, false, false, hotspotAuthorized = true), false, 0))
        assertEquals(FallbackAction.HOTSPOT_UNSUPPORTED, MobileFallbackPolicy.decide(
            FallbackObservation(false, false, false, hotspotAuthorized = false), false, 0))
    }

    @Test fun homeRecoveryWaitsForFullStabilityWindowBeforeReleasingFallback() {
        val restoredLan = FallbackObservation(true, false, true, espWifiValidated = false)
        assertEquals(FallbackAction.WAIT_FOR_HOME_STABILITY, MobileFallbackPolicy.decide(
            restoredLan, true, MobileFallbackPolicy.HOME_STABILITY_MS - 1))
        assertEquals(FallbackAction.STOP_HOTSPOT, MobileFallbackPolicy.decide(
            restoredLan, true, MobileFallbackPolicy.HOME_STABILITY_MS))
    }

    @Test fun retryBackoffIsBoundedAndDoesNotSpin() {
        assertEquals(2_000L, MobileFallbackRetryPolicy.delayFor(0))
        assertEquals(4_000L, MobileFallbackRetryPolicy.delayFor(1))
        assertEquals(60_000L, MobileFallbackRetryPolicy.delayFor(5))
        assertEquals(60_000L, MobileFallbackRetryPolicy.delayFor(99))
    }

    @Test fun negativeRetryAttemptUsesInitialDelay() {
        assertEquals(2_000L, MobileFallbackRetryPolicy.delayFor(-1))
    }

    /**
     * B6a-06: an ESP reached through our own LocalOnly/root soft AP also reports
     * `espRoutedOverWifi=true`. Treating that as "home Wi-Fi is back" released the hot spot 30 s
     * after it started and the ESP dropped with it, in a loop. Only a route that is not our own
     * AP may count as home recovery.
     */
    @Test fun espCarriedByOurOwnHotspotIsNotMistakenForRestoredHomeWifi() {
        val viaOwnHotspot = FallbackObservation(
            wifiAvailable = true,
            wifiValidated = false,
            espRoutedOverWifi = true,
            espOnOwnHotspot = true,
        )
        assertEquals(FallbackAction.KEEP_HOTSPOT,
            MobileFallbackPolicy.decide(viaOwnHotspot, hotspotActive = true, homeStableForMs = 0L))
        // Well past the old 30 s self-release window, the AP must still stay up.
        assertEquals(FallbackAction.KEEP_HOTSPOT,
            MobileFallbackPolicy.decide(viaOwnHotspot, hotspotActive = true,
                homeStableForMs = MobileFallbackPolicy.HOME_STABILITY_MS * 10))
    }

    @Test fun leavingTheHotspotForRealHomeWifiStillReleasesIt() {
        val home = FallbackObservation(true, true, true, espOnOwnHotspot = false)
        assertEquals(FallbackAction.WAIT_FOR_HOME_STABILITY,
            MobileFallbackPolicy.decide(home, hotspotActive = true,
                homeStableForMs = MobileFallbackPolicy.HOME_STABILITY_MS - 1))
        assertEquals(FallbackAction.STOP_HOTSPOT,
            MobileFallbackPolicy.decide(home, hotspotActive = true,
                homeStableForMs = MobileFallbackPolicy.HOME_STABILITY_MS))
    }
}
