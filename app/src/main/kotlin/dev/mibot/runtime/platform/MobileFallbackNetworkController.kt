package dev.mibot.runtime.platform

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.TetheringManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

data class MobileFallbackNetworkState(
    val enabled: Boolean = false,
    val internetValidated: Boolean? = null,
    val wifiTransport: Boolean? = null,
    val wifiValidated: Boolean? = null,
    val cellularTransport: Boolean? = null,
    val cellularValidated: Boolean? = null,
    val cloudEgress: String = "PLATFORM_DEFAULT",
    val hotspotActive: Boolean = false,
    /** Android-reported WifiNetworkSpecifier STA concurrency; not LocalOnlyHotspot/LTE validation. */
    val staConcurrencyForLocalOnlyConnectionsSupported: Boolean? = null,
    /** Android-reported STA + AP concurrency; device behavior still requires LocalOnlyHotspot testing. */
    val staApConcurrencySupported: Boolean? = null,
    val ssid: String? = null,
    val state: String = "DISABLED",
    val error: String? = null,
    /** How the ESP Wi-Fi route was selected: NONE, HOTSPOT, ROUTE or FALLBACK_LAN. */
    val espRouteSelection: String = "NONE",
)

internal data class FallbackObservation(
    val wifiAvailable: Boolean?,
    val wifiValidated: Boolean,
    val espRoutedOverWifi: Boolean?,
    /** Default route may be cellular; it does not prove home Wi-Fi has recovered. */
    val internetValidated: Boolean = false,
    /** Validation state of the exact Wi-Fi network whose route reaches the ESP. */
    val espWifiValidated: Boolean = false,
    val hotspotAuthorized: Boolean = true,
    /**
     * The ESP address sits inside *our own* fallback AP subnet. That also reports
     * `espRoutedOverWifi=true`, but it is not home recovery: releasing the AP would drop the
     * only route to the ESP, which then reconnects into a start/stop loop.
     */
    val espOnOwnHotspot: Boolean = false,
)

internal enum class FallbackAction { WAIT_FOR_NETWORK, START_HOTSPOT, KEEP_HOTSPOT, KEEP_HOME_WIFI, WAIT_FOR_HOME_STABILITY, STOP_HOTSPOT, HOTSPOT_UNSUPPORTED }
internal enum class CloudEgressPath { WIFI, CELLULAR, PLATFORM_DEFAULT }

internal object MobileFallbackNetworkPolicy {
    fun isValidatedInternet(hasInternet: Boolean, validated: Boolean): Boolean = hasInternet && validated

    fun acceptHotspotCallback(
        requestGeneration: Long,
        currentGeneration: Long,
        enabled: Boolean,
        closed: Boolean,
    ): Boolean = requestGeneration == currentGeneration && enabled && !closed

    fun staApConcurrencySupported(apiLevel: Int, query: () -> Boolean): Boolean? =
        if (apiLevel >= Build.VERSION_CODES.R) runCatching(query).getOrNull() else null

    fun staConcurrencyForLocalOnlyConnectionsSupported(
        apiLevel: Int,
        query: () -> Boolean,
    ): Boolean? = if (apiLevel >= Build.VERSION_CODES.S) runCatching(query).getOrNull() else null

    fun shouldRequestCellular(enabled: Boolean, wifiValidated: Boolean): Boolean = enabled && !wifiValidated

    fun cloudEgress(wifiValidated: Boolean, cellularValidated: Boolean): CloudEgressPath = when {
        wifiValidated -> CloudEgressPath.WIFI
        cellularValidated -> CloudEgressPath.CELLULAR
        else -> CloudEgressPath.PLATFORM_DEFAULT
    }

    fun applyRootStartResult(
        current: MobileFallbackNetworkState,
        started: Boolean,
        closed: Boolean,
        reason: String,
    ): MobileFallbackNetworkState = when {
        closed -> current.copy(state = "CLOSED")
        !current.enabled -> current.copy(state = "DISABLED")
        started -> current.copy(state = "HOTSPOT_STARTED_WAITING_ESP", error = null)
        else -> current.copy(
            state = "HOTSPOT_MANUAL_REQUIRED",
            error = "HOTSPOT_MANUAL_REQUIRED:$reason",
        )
    }

    fun sanitizeVisibleError(
        currentError: String?,
        hotspotActive: Boolean,
        wifiValidated: Boolean,
        cellularValidated: Boolean,
    ): String? = when {
        hotspotActive -> currentError?.takeUnless {
            it.startsWith("HOTSPOT_MANUAL_REQUIRED") ||
                it.contains("共享热点") ||
                it.contains("无法自动开启")
        }
        wifiValidated || cellularValidated -> currentError?.takeUnless {
            it.startsWith("CELLULAR_NETWORK_REQUEST_FAILED:")
        }
        else -> currentError
    }
}

internal enum class EspRouteKind { NONE, HOTSPOT, ROUTE, FALLBACK_LAN }

internal data class EspRouteChoice(val kind: EspRouteKind, val index: Int?) {
    companion object { val NONE = EspRouteChoice(EspRouteKind.NONE, null) }
}

internal object EspWifiRoutePolicy {
    /** Return the unique most-specific matching Wi-Fi route; null means absent or ambiguous. */
    fun chooseUniqueBestPrefix(prefixes: List<Int?>): Int? {
        val best = prefixes.filterNotNull().maxOrNull() ?: return null
        val winners = prefixes.indices.filter { prefixes[it] == best }
        return winners.singleOrNull()
    }

    /**
     * The direct local Wi-Fi network to fall back to when the configured ESP address cannot be
     * matched to a route (a domain such as `mibot9.local`, or an old IP outside the current subnet).
     *
     * The phone joined to the ESP's own SoftAP is an *unvalidated* Wi-Fi Network with no internet:
     * that is exactly the direct local link worth binding. A validated network is only accepted when
     * it is the sole Wi-Fi network, because it may be a home network the ESP is not on. More than one
     * unvalidated candidate is ambiguous and must not be guessed.
     */
    fun chooseFallbackIndex(candidates: List<WifiRouteCandidate>): Int? {
        if (candidates.isEmpty()) return null
        val directLocal = candidates.indices.filter { !candidates[it].validated }
        return when {
            directLocal.size == 1 -> directLocal.single()
            directLocal.size > 1 -> null
            candidates.size == 1 -> 0
            else -> null
        }
    }

    /**
     * Pick the Wi-Fi route the ESP client should bind, from the exact prefix match first and then
     * from the fallback policy. [routeMatchPrefixes] is index-aligned with [candidates].
     *
     * Our own hotspot deliberately returns HOTSPOT with no Network: the tethered AP has no stable
     * ConnectivityManager Network to bind, so the client keeps using the kernel's directly attached
     * subnet and the BLE-verified AP scan instead.
     */
    fun selectRoute(
        espAddress: InetAddress?,
        hotspotSubnet: EspHotspotSubnet?,
        routeMatchPrefixes: List<Int?>,
        candidates: List<WifiRouteCandidate>,
    ): EspRouteChoice {
        if (espAddress != null && hotspotSubnet?.contains(espAddress.hostAddress ?: "") == true)
            return EspRouteChoice(EspRouteKind.HOTSPOT, null)
        chooseUniqueBestPrefix(routeMatchPrefixes)?.let { return EspRouteChoice(EspRouteKind.ROUTE, it) }
        if (hotspotSubnet != null) return EspRouteChoice(EspRouteKind.HOTSPOT, null)
        val fallback = chooseFallbackIndex(candidates) ?: return EspRouteChoice.NONE
        return EspRouteChoice(EspRouteKind.FALLBACK_LAN, fallback)
    }
}

/** Host-testable description of one Wi-Fi Network candidate, without holding an Android Network. */
internal data class WifiRouteCandidate(val interfaceName: String, val validated: Boolean)

internal object MobileFallbackPolicy {
    const val HOME_STABILITY_MS = 30_000L

    fun decide(observation: FallbackObservation, hotspotActive: Boolean, homeStableForMs: Long): FallbackAction = when {
        observation.wifiAvailable == null -> FallbackAction.WAIT_FOR_NETWORK
        !observation.wifiAvailable -> when {
            hotspotActive -> FallbackAction.KEEP_HOTSPOT
            observation.hotspotAuthorized -> FallbackAction.START_HOTSPOT
            else -> FallbackAction.HOTSPOT_UNSUPPORTED
        }
        // Only a route that is not our own AP can count as home recovery. The ESP attached to
        // our AP reports `espRoutedOverWifi=true` too, and treating that as "home is back" used
        // to release the AP 30 s after it started, dropping the ESP in a loop.
        observation.espRoutedOverWifi == true && !observation.espOnOwnHotspot -> when {
            !hotspotActive -> FallbackAction.KEEP_HOME_WIFI
            homeStableForMs >= HOME_STABILITY_MS -> FallbackAction.STOP_HOTSPOT
            else -> FallbackAction.WAIT_FOR_HOME_STABILITY
        }
        hotspotActive -> FallbackAction.KEEP_HOTSPOT
        else -> FallbackAction.STOP_HOTSPOT
    }
}

internal object MobileFallbackRetryPolicy {
    const val BASE_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 60_000L
    const val MAX_SHIFT = 5

    fun delayFor(attempt: Int): Long =
        (BASE_DELAY_MS shl attempt.coerceIn(0, MAX_SHIFT)).coerceAtMost(MAX_DELAY_MS)
}

/** Owns phone network fallback. ESP provisioning and control remain on existing BLE/Wi-Fi clients. */
class MobileFallbackNetworkController(
    context: Context,
    private val scope: CoroutineScope,
    private val restoreEspWifi: () -> Unit,
    private val espWifiConnected: () -> Boolean,
) {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val preferences = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private var espAddress: () -> String? = { null }
    private val mutable = MutableStateFlow(
        MobileFallbackNetworkState(
            // Automatic recovery is the product default. A persisted user opt-out remains respected.
            enabled = preferences.getBoolean(KEY_ENABLED, true),
            staConcurrencyForLocalOnlyConnectionsSupported = MobileFallbackNetworkPolicy
                .staConcurrencyForLocalOnlyConnectionsSupported(Build.VERSION.SDK_INT) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        wifi.isStaConcurrencyForLocalOnlyConnectionsSupported
                    } else {
                        error("STA concurrency query requires API 31")
                    }
                },
            staApConcurrencySupported = MobileFallbackNetworkPolicy.staApConcurrencySupported(Build.VERSION.SDK_INT) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) wifi.isStaApConcurrencySupported
                else error("STA + AP concurrency query requires API 30")
            },
        )
    )
    val state: StateFlow<MobileFallbackNetworkState> = mutable.asStateFlow()
    private val mutableCloudNetwork = MutableStateFlow<Network?>(null)
    /** Explicit cloud egress route; ESP Wi-Fi routing is selected independently below. */
    val cloudNetwork: StateFlow<Network?> = mutableCloudNetwork.asStateFlow()
    private val mutableEspNetwork = MutableStateFlow<Network?>(null)
    /** Wi-Fi route matching the configured ESP address, independent of the system default route. */
    val espNetwork: StateFlow<Network?> = mutableEspNetwork.asStateFlow()
    private val mutableEspRouteGateway = MutableStateFlow<String?>(null)
    /**
     * Gateway IPv4 of the selected [espNetwork]. On an ESP-hosted SoftAP the ESP itself is that
     * gateway, so EspWifiClient may probe it (with a BLE-verified boot) when the saved IP is stale.
     */
    val espRouteGateway: StateFlow<String?> = mutableEspRouteGateway.asStateFlow()
    private val mutableHotspotSubnet = MutableStateFlow<EspHotspotSubnet?>(null)
    val hotspotSubnet: StateFlow<EspHotspotSubnet?> = mutableHotspotSubnet.asStateFlow()

    private val stateLock = Any()

    fun setEspAddressProvider(provider: () -> String?) {
        synchronized(stateLock) {
            espAddress = provider
            refresh()
        }
    }

    private val wifiNetworks = ConcurrentHashMap<Network, Boolean>()
    private var wifiObservationReady = false
    private var internetCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularNetwork: Network? = null
    private var cellularRetryJob: Job? = null
    private var cellularRetryAttempt = 0
    private var hotspotOwned = false
    private var hotspotOwnedViaRoot = false
    private var hotspotStarting = false
    private var hotspotPrivilegeMissing = false
    private var hotspotPollJob: Job? = null
    private var tetherRequest: TetheringManager.TetheringRequest? = null
    private var homeStableSinceMs: Long? = null
    private var stopHotspotJob: Job? = null
    private var retryJob: Job? = null
    private var retryAttempt = 0
    private var closed = false
    /** Privileged shell runs off the caller thread so refresh() can never freeze the UI/STOP. */
    private val rootCommands = RootCommandRunner(scope)

    fun start() {
        synchronized(stateLock) {
            closed = false
            if (internetCallback != null) return
            val internet = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
            }
            val wifiNetworksCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(stateLock) {
                        wifiNetworks[network] = false
                        refresh()
                    }
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { refresh() }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    synchronized(stateLock) {
                        wifiNetworks[network] = MobileFallbackNetworkPolicy.isValidatedInternet(
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        )
                        refresh()
                    }
                }
                override fun onLost(network: Network) {
                    synchronized(stateLock) {
                        wifiNetworks.remove(network)
                        refresh()
                    }
                }
            }
            internetCallback = internet
            wifiCallback = wifiNetworksCallback
            runCatching {
                connectivity.registerDefaultNetworkCallback(internet)
                val wifiRequestBuilder = NetworkRequest.Builder()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    wifiRequestBuilder.clearCapabilities()
                } else {
                    wifiRequestBuilder
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                }
                val wifiRequest = wifiRequestBuilder
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                connectivity.registerNetworkCallback(wifiRequest, wifiNetworksCallback)
                connectivity.allNetworks.forEach { network ->
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                        wifiNetworks[network] = MobileFallbackNetworkPolicy.isValidatedInternet(
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        )
                    }
                }
                wifiObservationReady = true
            }.onFailure {
                runCatching { connectivity.unregisterNetworkCallback(internet) }
                runCatching { connectivity.unregisterNetworkCallback(wifiNetworksCallback) }
                internetCallback = null
                wifiCallback = null
                mutable.update { it.copy(state = "ERROR", error = "NETWORK_CALLBACK_FAILED") }
            }
            if (hotspotPollJob?.isActive != true) {
                hotspotPollJob = scope.launch {
                    while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                        delay(3500L)
                        refresh()
                    }
                }
            }
            refresh()
        }
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
            mutable.update {
                it.copy(
                    enabled = enabled,
                    error = null,
                    cloudEgress = if (enabled) it.cloudEgress else CloudEgressPath.PLATFORM_DEFAULT.name,
                    state = if (enabled) "WAITING_NETWORK" else "DISABLED",
                )
            }
            if (enabled) {
                hotspotPrivilegeMissing = false
                start()
                refresh()
            } else {
                homeStableSinceMs = null
                stopHotspotJob?.cancel()
                stopHotspotJob = null
                stopCellularRequest()
                mutableCloudNetwork.value = null
                stopHotspot("DISABLED")
            }
        }
    }

    fun refreshNow() = refresh()

    fun close() {
        synchronized(stateLock) {
            closed = true
            hotspotPollJob?.cancel(); hotspotPollJob = null
            stopHotspotJob?.cancel(); stopHotspotJob = null
            retryJob?.cancel(); retryJob = null
            homeStableSinceMs = null
            stopCellularRequest()
            internetCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            wifiCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            internetCallback = null
            wifiCallback = null
            wifiNetworks.clear()
            wifiObservationReady = false
            mutableCloudNetwork.value = null
            mutableEspNetwork.value = null
            mutableEspRouteGateway.value = null
            mutableHotspotSubnet.value = null
            mutable.update {
                it.copy(
                    internetValidated = null,
                    wifiTransport = null,
                    wifiValidated = null,
                    cloudEgress = CloudEgressPath.PLATFORM_DEFAULT.name,
                )
            }
            stopHotspot("CLOSED")
        }
    }

    private fun refresh() {
        synchronized(stateLock) {
            if (closed) return
            val defaultNetwork = connectivity.activeNetwork
            val default = defaultNetwork?.let(connectivity::getNetworkCapabilities)
            val internetValidated = default?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val wifiAvailable = wifiNetworks.isNotEmpty()
            val wifiValidated = wifiNetworks.values.any { it }
            // The STA interface set comes from the actual Wi-Fi Networks Android reports, never from
            // their validation state: a home Wi-Fi without internet is still a STA uplink, and the
            // tethered AP can appear as an unvalidated Wi-Fi Network without being one.
            val wifiNetworkList = wifiNetworks.keys.toList()
            val staInterfaceNames = wifiNetworkList.mapNotNull { network ->
                connectivity.getLinkProperties(network)?.interfaceName?.takeIf { it.isNotBlank() }
            }.toSet()
            val hotspotSubnet = EspHotspotSubnetProbe.detect(staInterfaceNames)
            mutableHotspotSubnet.value = hotspotSubnet
            val espAddress = espAddress()?.toIpv4Address()
            // When the ESP endpoint lives on the tethered AP subnet, use the kernel's local route
            // (unbound socket) instead of Network binding: the AP's ConnectivityManager Network is
            // unstable to bind and would otherwise flip-flop against the hotspot subnet route.
            val espInHotspot = espAddress != null &&
                hotspotSubnet?.contains(espAddress.hostAddress ?: "") == true
            val routeCandidates = wifiNetworkList.map { network ->
                WifiRouteCandidate(
                    interfaceName = connectivity.getLinkProperties(network)?.interfaceName.orEmpty(),
                    validated = wifiNetworks[network] == true,
                )
            }
            val routePrefixes = wifiNetworkList.map { network ->
                val address = espAddress
                if (address == null) null
                else connectivity.getLinkProperties(network)?.routes
                    ?.filter { it.matches(address) }?.maxOfOrNull { it.destination.prefixLength }
            }
            val routeChoice = EspWifiRoutePolicy.selectRoute(espAddress, hotspotSubnet, routePrefixes, routeCandidates)
            val espWifiNetwork = when (routeChoice.kind) {
                EspRouteKind.ROUTE, EspRouteKind.FALLBACK_LAN -> routeChoice.index?.let { wifiNetworkList.getOrNull(it) }
                else -> null
            }
            mutableEspNetwork.value = espWifiNetwork
            mutableEspRouteGateway.value = espWifiNetwork?.let { network ->
                connectivity.getLinkProperties(network)?.routes?.let { routes ->
                    val default = routes.firstOrNull {
                        it.destination.prefixLength == 0 && it.gateway is Inet4Address
                    }?.gateway
                    (default ?: routes.firstOrNull { it.gateway is Inet4Address }?.gateway)?.hostAddress
                }
            }
            val espRoutedOverWifi = when {
                espInHotspot -> true
                !wifiAvailable -> false
                espAddress == null -> null
                else -> routeChoice.kind == EspRouteKind.ROUTE
            }
            val cellularCapabilities = cellularNetwork?.let(connectivity::getNetworkCapabilities)
            val cellularValidated = cellularCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                cellularCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                cellularCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val enabled = mutable.value.enabled
            val observation = FallbackObservation(
                wifiAvailable = if (wifiObservationReady) wifiAvailable else null,
                wifiValidated = wifiValidated,
                espRoutedOverWifi = espRoutedOverWifi,
                internetValidated = internetValidated == true,
                espWifiValidated = espWifiNetwork?.let { wifiNetworks[it] } == true,
                hotspotAuthorized = enabled,
                espOnOwnHotspot = espInHotspot,
            )
            mutable.update { current ->
                val visibleError = MobileFallbackNetworkPolicy.sanitizeVisibleError(
                    currentError = current.error,
                    hotspotActive = hotspotSubnet != null,
                    wifiValidated = wifiValidated,
                    cellularValidated = cellularValidated,
                )
                current.copy(
                    internetValidated = internetValidated,
                    wifiTransport = wifiAvailable,
                    wifiValidated = if (wifiAvailable) wifiValidated else null,
                    hotspotActive = hotspotSubnet != null,
                    cellularTransport = cellularCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    cellularValidated = if (cellularCallback != null) cellularValidated else null,
                    error = visibleError,
                    espRouteSelection = routeChoice.kind.name,
                )
            }
            if (!enabled) {
                homeStableSinceMs = null
                stopHotspotJob?.cancel()
                stopHotspotJob = null
                stopCellularRequest()
                mutableCloudNetwork.value = null
                mutable.update { it.copy(cloudEgress = CloudEgressPath.PLATFORM_DEFAULT.name) }
                return
            }

            if (MobileFallbackNetworkPolicy.shouldRequestCellular(enabled, wifiValidated)) {
                ensureCellularRequest()
            } else {
                stopCellularRequest()
            }
            val preferredWifi = wifiNetworks.entries.firstOrNull { (network, validated) ->
                validated && (network == espWifiNetwork || network == defaultNetwork)
            }?.key ?: wifiNetworks.entries.firstOrNull { it.value }?.key
            val path = MobileFallbackNetworkPolicy.cloudEgress(preferredWifi != null, cellularValidated)
            mutable.update { it.copy(cloudEgress = path.name) }
            mutableCloudNetwork.value = when (path) {
                CloudEgressPath.WIFI -> preferredWifi
                CloudEgressPath.CELLULAR -> cellularNetwork
                CloudEgressPath.PLATFORM_DEFAULT -> null
            }

            // Recovery requires the same validated Wi-Fi network to reach both the
            // ESP and the internet. The default internet route may still be cellular.
            // Our own AP also reports `espRoutedOverWifi=true`; it must not start the home
            // stability window, or leaving it would release the AP without the 30 s guard.
            val homeUsable = espRoutedOverWifi == true && !espInHotspot
            if (homeUsable) {
                if (homeStableSinceMs == null) homeStableSinceMs = android.os.SystemClock.elapsedRealtime()
            } else {
                homeStableSinceMs = null
                stopHotspotJob?.cancel()
                stopHotspotJob = null
            }
            val stableFor = homeStableSinceMs?.let { android.os.SystemClock.elapsedRealtime() - it } ?: 0L
            if (retryJob?.isActive == true) return
            when (MobileFallbackPolicy.decide(observation, hotspotSubnet != null, stableFor)) {
                FallbackAction.WAIT_FOR_NETWORK -> mutable.update { it.copy(state = "WAITING_NETWORK") }
                FallbackAction.KEEP_HOME_WIFI -> mutable.update {
                    it.copy(state = if (wifiValidated) "HOME_INTERNET" else "HOME_LAN_NO_INTERNET")
                }
                FallbackAction.HOTSPOT_UNSUPPORTED -> mutable.update {
                    it.copy(state = "HOTSPOT_UNSUPPORTED", error = "HOTSPOT_FALLBACK_NOT_AUTHORIZED")
                }
                FallbackAction.START_HOTSPOT -> startHotspot()
                FallbackAction.KEEP_HOTSPOT -> mutable.update { it.copy(state = "MOBILE_FALLBACK") }
                FallbackAction.WAIT_FOR_HOME_STABILITY -> {
                    mutable.update { it.copy(state = "HOME_RESTORING") }
                    if (stopHotspotJob?.isActive != true) {
                        stopHotspotJob = scope.launch {
                            delay(MobileFallbackPolicy.HOME_STABILITY_MS - stableFor)
                            refresh()
                        }
                    }
                }
                FallbackAction.STOP_HOTSPOT -> {
                    stopHotspotJob?.cancel(); stopHotspotJob = null
                    if (hotspotOwned) stopHotspot(if (wifiValidated) "HOME_INTERNET" else "HOME_LAN_NO_INTERNET")
                    else mutable.update { it.copy(state = if (wifiValidated) "HOME_INTERNET" else "HOME_LAN_NO_INTERNET") }
                }
            }
        }
    }

    private fun ensureCellularRequest() {
        synchronized(stateLock) {
            if (closed || cellularCallback != null || cellularRetryJob?.isActive == true) return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(stateLock) {
                        cellularNetwork = network
                        refresh()
                    }
                }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    synchronized(stateLock) {
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            cellularNetwork = network
                            refresh()
                        }
                    }
                }
                override fun onLost(network: Network) {
                    synchronized(stateLock) {
                        if (cellularNetwork == network) cellularNetwork = null
                        refresh()
                    }
                }
                override fun onUnavailable() {
                    synchronized(stateLock) {
                        cellularCallback = null
                        cellularNetwork = null
                        scheduleCellularRetry()
                        refresh()
                    }
                }
            }
            cellularCallback = callback
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching { connectivity.requestNetwork(request, callback, Handler(Looper.getMainLooper()), CELLULAR_REQUEST_TIMEOUT_MS) }
                .onFailure {
                    cellularCallback = null
                    cellularNetwork = null
                    mutable.update { current -> current.copy(error = "CELLULAR_NETWORK_REQUEST_FAILED:${it.javaClass.simpleName}") }
                    scheduleCellularRetry()
                    refresh()
                }
        }
    }

    private fun scheduleCellularRetry() {
        synchronized(stateLock) {
            if (closed || !mutable.value.enabled || cellularRetryJob?.isActive == true) return
            val wait = MobileFallbackRetryPolicy.delayFor(cellularRetryAttempt)
            cellularRetryAttempt = (cellularRetryAttempt + 1).coerceAtMost(MobileFallbackRetryPolicy.MAX_SHIFT)
            cellularRetryJob = scope.launch {
                delay(wait)
                synchronized(stateLock) {
                    cellularRetryJob = null
                    if (closed) return@synchronized
                    val wifiValidated = wifiNetworks.values.any { it }
                    if (MobileFallbackNetworkPolicy.shouldRequestCellular(mutable.value.enabled, wifiValidated)) {
                        ensureCellularRequest()
                    }
                }
            }
        }
    }

    private fun stopCellularRequest() {
        synchronized(stateLock) {
            cellularRetryJob?.cancel(); cellularRetryJob = null
            cellularRetryAttempt = 0
            cellularCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            cellularCallback = null
            cellularNetwork = null
            mutable.update { it.copy(cellularTransport = null, cellularValidated = null) }
        }
    }

    /**
     * Real Wi-Fi tethering first (shares mobile data, reuses the system's saved SSID/key).
     * Android requires TETHER_PRIVILEGED: ordinary APK installations normally cannot start it.
     * On a KernelSU-rooted device, fall back to `cmd wifi start-softap` with a stable
     * generated SSID/passphrase so the ESP can auto-reconnect. A soft AP started this way
     * does not forward mobile data, but the ESP only needs the local link; the phone itself
     * keeps its own cellular/Tailscale internet. A hotspot the user enabled independently
     * is never stopped.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun startHotspot() {
        synchronized(stateLock) {
            if (hotspotStarting || hotspotOwned || hotspotPrivilegeMissing || closed || !mutable.value.enabled) return
            if (Build.VERSION.SDK_INT < 36) {
                // TetheringManager is only in the public SDK from API 36 onward.
                // On older Android, use the existing root-assisted AP path instead.
                rootStartHotspot("TETHERING_API_UNAVAILABLE")
                return
            }
            hotspotStarting = true
            mutable.update { it.copy(state = "HOTSPOT_STARTING", error = null) }
            val manager = app.getSystemService(TetheringManager::class.java)
            if (manager == null) { hotspotStarting = false; rootStartHotspot("TETHERING_SERVICE_UNAVAILABLE"); return }
            val request = TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build()
            tetherRequest = request
            try {
                manager.startTethering(request, app.mainExecutor, object : TetheringManager.StartTetheringCallback {
                    override fun onTetheringStarted() {
                        synchronized(stateLock) {
                            hotspotStarting = false
                            hotspotOwned = true
                            if (closed || !mutable.value.enabled) {
                                stopHotspot(if (closed) "CLOSED" else "DISABLED")
                                return
                            }
                            mutable.update { it.copy(state = "HOTSPOT_STARTED_WAITING_ESP", error = null) }
                            refresh()
                        }
                    }
                    override fun onTetheringFailed(error: Int) {
                        synchronized(stateLock) {
                            hotspotStarting = false
                            tetherRequest = null
                            rootStartHotspot("TETHERING_FAILED_$error")
                        }
                    }
                })
            } catch (exception: Exception) {
                hotspotStarting = false
                tetherRequest = null
                rootStartHotspot(exception.javaClass.simpleName)
            }
        }
    }

    /** KernelSU/system `cmd wifi start-softap` fallback with a stable ESP-friendly config. */
    private fun rootStartHotspot(reason: String) {
        synchronized(stateLock) {
            if (hotspotOwned || hotspotStarting || closed || !mutable.value.enabled) return
            // Claim the start synchronously so a second refresh cannot launch a duplicate su.
            hotspotStarting = true
            val command = buildString {
                append("cmd wifi start-softap ")
                append(rootHotspotSsid())
                append(" wpa2 ")
                append(rootHotspotPassphrase())
                append(" -b 2")
            }
            mutable.update { it.copy(state = "HOTSPOT_STARTING", error = null) }
            rootCommands.run(command) { started ->
                synchronized(stateLock) {
                    hotspotStarting = false
                    if (started) {
                        hotspotOwned = true
                        hotspotOwnedViaRoot = true
                    }
                    if (closed || !mutable.value.enabled) {
                        // close() or setEnabled(false) already ran before this AP finished starting; never leave it running.
                        val targetState = if (closed) "CLOSED" else "DISABLED"
                        if (started) stopHotspot(targetState)
                        else mutable.update { MobileFallbackNetworkPolicy.applyRootStartResult(it, started, closed, reason) }
                    } else {
                        if (!started) hotspotPrivilegeMissing = true
                        mutable.update { MobileFallbackNetworkPolicy.applyRootStartResult(it, started, closed, reason) }
                        // The result arrived off the main thread; resync visibility now instead of letting
                        // the previous snapshot (or "starting") linger until the next 3.5 s poll.
                        refresh()
                    }
                }
            }
        }
    }

    /** The ESP stores nothing: it reconnects to any visible AP it already knows. Keep both stable. */
    private fun rootHotspotSsid(): String {
        val existing = preferences.getString(KEY_ROOT_HOTSPOT_SSID, null)
        if (!existing.isNullOrBlank()) return existing
        val ssid = "MiBot-AP-" + (1000..9999).random()
        preferences.edit().putString(KEY_ROOT_HOTSPOT_SSID, ssid).apply()
        return ssid
    }

    private fun rootHotspotPassphrase(): String {
        val existing = preferences.getString(KEY_ROOT_HOTSPOT_PASS, null)
        if (!existing.isNullOrBlank()) return existing
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val pass = (1..12).map { alphabet.random() }.joinToString("")
        preferences.edit().putString(KEY_ROOT_HOTSPOT_PASS, pass).apply()
        return pass
    }

    private fun stopHotspot(reason: String) {
        synchronized(stateLock) {
            if (!hotspotOwned) {
                // Never shut down a tethered hotspot that the user enabled independently.
                mutable.update { it.copy(state = reason) }
                return
            }
            hotspotOwned = false
            val viaRoot = hotspotOwnedViaRoot
            hotspotOwnedViaRoot = false
            val request = tetherRequest
            tetherRequest = null
            if (Build.VERSION.SDK_INT >= 36 && request != null) {
                runCatching {
                    app.getSystemService(TetheringManager::class.java)
                        ?.stopTethering(request, app.mainExecutor, object : TetheringManager.StopTetheringCallback {})
                }
            }
            if (viaRoot) {
                // Only stop an AP this controller started via root; never a user-enabled hotspot.
                // Not waited on: this runs from UI/callback threads and a hung su must not block.
                rootCommands.run("cmd wifi stop-softap") {
                    synchronized(stateLock) { if (!closed) refresh() }
                }
            }
            mutable.update { it.copy(state = reason) }
        }
    }

    private fun String.toIpv4Address(): InetAddress? {
        val host = runCatching {
            if (startsWith("http://") || startsWith("https://")) java.net.URI(this).host else substringBefore(':')
        }.getOrNull() ?: return null
        if (!host.matches(Regex("""(?:[0-9]{1,3}\.){3}[0-9]{1,3}"""))) return null
        if (host.split('.').any { it.toIntOrNull() !in 0..255 }) return null
        return runCatching { InetAddress.getByAddress(host.split('.').map { it.toInt().toByte() }.toByteArray()) }.getOrNull()
    }

    private companion object {
        const val PREFERENCES = "mobile-fallback-network"
        const val KEY_ENABLED = "enabled"
        const val KEY_ROOT_HOTSPOT_SSID = "rootHotspotSsid"
        const val KEY_ROOT_HOTSPOT_PASS = "rootHotspotPass"
        const val PROVISION_TIMEOUT_MS = 20_000L
        const val ESP_ASSOCIATION_TIMEOUT_MS = 30_000L
        const val CELLULAR_REQUEST_TIMEOUT_MS = 15_000
    }
}
