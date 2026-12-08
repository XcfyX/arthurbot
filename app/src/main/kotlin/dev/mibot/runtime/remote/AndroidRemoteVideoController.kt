package dev.mibot.runtime.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.webrtc.SurfaceViewRenderer
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AndroidVideoStatus(
    val lanConnected: Boolean = false,
    val internetConnected: Boolean = false,
    val active: String = "NONE",
    val detail: String = "等待连接",
    val frame: Bitmap? = null,
    val frameAtMs: Long = 0,
    val batteryPercent: Int? = null,
)

/**
 * Android console receiver: existing Mi9 MJPEG over authenticated LAN first;
 * previously paired WebRTC viewer over WSS/ICE when LAN is unreachable.
 * Video has no motor path. Both link status probes remain independent.
 */
class AndroidRemoteVideoController(context: Context, private val scope: CoroutineScope) {
    private val local = AndroidLanPairing(context.applicationContext, scope)
    private val viewerId = AndroidViewerIdentity(context.applicationContext)
    private val cloud = AndroidWebRtcViewer(context.applicationContext, scope, viewerId) {
        val url = local.remoteEndpoint(); val device = local.deviceId(); val cert = local.viewerCertificate()
        if (url.isBlank() || device.isBlank() || cert.isBlank()) null else Triple(url, device, cert)
    }
    private val client = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val healthClient = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS).build()
    private val mutable = MutableStateFlow(AndroidVideoStatus())
    val status = mutable.asStateFlow()
    internal val remoteCommands = AndroidRemoteCommands(scope, local, cloud)
    val remoteControl = remoteCommands.state
    val candidates = local.hosts
    val pairingState = local.pairing
    val pairingCode = local.pairingCode
    val internetCredentialState = local.internetCredential
    val internetStatus = cloud.status
    private var monitor: Job? = null
    private var controlMonitor: Job? = null
    private var stream: Job? = null
    private var activeCall: Call? = null
    private var wanted = false
    /** Screen intent survives background/foreground; motor presses never do. */
    private var previewRequested = false
    private var viewerForeground = true
    private var lastInternetFingerprint = ""
    private var lastInternetRefresh = 0L
    private var lanCooldownUntil = 0L
    private var lanFailures = 0
    private var streamStartedAt = 0L
    private var observedHost = ""

    fun start() {
        local.discover()
        // Manual HOLD renewals must not depend on the camera's HTTP health or battery probes.
        // Those may block for seconds even while the authenticated Host WebSocket is healthy.
        if (controlMonitor?.isActive != true) {
            controlMonitor = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    remoteCommands.updateNetwork()
                    delay(300L)
                }
            }
        }
        if (monitor?.isActive == true) return
        monitor = scope.launch(Dispatchers.IO) {
            while (isActive) {
                // Cloud control must initialize even when LAN video/HTTP health is slow.
                val endpoint = local.remoteEndpoint()
                val credentials = endpoint + "|" + local.deviceId() + "|" + local.viewerCertificate()
                if (credentials != lastInternetFingerprint) {
                    cloud.stop()
                    lastInternetFingerprint = credentials
                    if (endpoint.isNotBlank()) cloud.start()
                }
                val host = local.savedHost()
                if (host != observedHost) {
                    // An already playing MJPEG stream belongs to the previous Host.
                    // Replace the stream when switching from LAN IP to Tailscale IP.
                    observedHost = host
                    stopStream()
                    lanCooldownUntil = 0L
                    lanFailures = 0
                    mutable.value = mutable.value.copy(lanConnected = false, frame = null)
                }
                // When DHCP changes, authenticate discovered/previous Host addresses before switching.
                val localReady = local.localOnline() ||
                    (local.recoverPairedHost() && local.localOnline())
                val battery = remoteCommands.state.value.batteryPercent()
                val lastFrame = mutable.value.frameAtMs
                val started = streamStartedAt
                if (wanted && mutable.value.active == "LAN" && started > 0L &&
                    SystemClock.elapsedRealtime() - (if (lastFrame > started) lastFrame else started) > 6000L) {
                    lanCooldownUntil = SystemClock.elapsedRealtime() + 10000L
                    stopStream()
                }
                val current = mutable.value
                mutable.value = current.copy(lanConnected = localReady, batteryPercent = battery,
                    internetConnected = cloud.robotOnline.value)
                if (localReady && (lastInternetRefresh == 0L ||
                    SystemClock.elapsedRealtime() - lastInternetRefresh >
                    (if (endpoint.isBlank()) 30_000L else 24L * 60 * 60 * 1000))) {
                    lastInternetRefresh = SystemClock.elapsedRealtime()
                    local.refreshInternetCredential(viewerId)
                }
                selectRoute()
                delay(1500)
            }
        }
    }
    fun stop() {
        monitor?.cancel(); monitor = null
        controlMonitor?.cancel(); controlMonitor = null
        remoteCommands.stop()
        wanted = false
        previewRequested = false
        stopStream()
        cloud.stop()
        lastInternetFingerprint = ""
        lastInternetRefresh = 0L
        observedHost = ""
        local.stop()
        mutable.value = AndroidVideoStatus(detail = "已断开")
    }
    @Synchronized fun requestVideo(on: Boolean) {
        previewRequested = on
        wanted = on && viewerForeground
        selectRoute()
    }

    /** Pause transport while hidden without forgetting a still-mounted video page. */
    @Synchronized fun setViewerForeground(active: Boolean) {
        viewerForeground = active
        wanted = previewRequested && active
        selectRoute()
    }
    fun discover() { local.discover() }
    fun pair(host: String) { local.pair(host, viewerId) }
    fun confirmPairingCode(entered: String): Boolean = local.confirmPairingCode(entered)
    fun connectByAddress(address: String) { local.connectByAddress(address, viewerId) }
    fun reconnect() {
        if (monitor?.isActive != true) start()
        else {
            if (!cloud.connected.value) cloud.retryNow()
            selectRoute()
        }
    }
    fun refreshInternetCredential() {
        scope.launch(Dispatchers.IO) { local.refreshInternetCredential(viewerId) }
    }
    fun hasInternetCredential(): Boolean = local.hasInternetCredential()
    fun beginRemoteDrive(left: Int, right: Int): Boolean = remoteCommands.begin(left, right)
    fun moveRemoteDrive(left: Int, right: Int) = remoteCommands.move(left, right)
    fun releaseRemoteDrive() = remoteCommands.release()
    fun stopRemoteRobot(): Boolean = remoteCommands.stopRobot()
    fun sendRemoteText(text: String): Boolean = remoteCommands.textCommand(text)
    fun requestRemoteReady(): Boolean = remoteCommands.requestReady()
    fun sendRemoteFiniteGoal(encoded: String): Boolean = remoteCommands.finiteGoal(encoded)
    fun resetRemoteTrajectory(): Boolean = remoteCommands.resetTrajectory()
    fun hasPairedDevice(): Boolean = local.cameraToken().isNotBlank()
    fun lastHost(): String = local.savedHost()
    fun createInternetRenderer(context: Context): SurfaceViewRenderer = cloud.createRenderer(context)
    fun detachInternetRenderer(view: SurfaceViewRenderer) = cloud.detachRenderer(view)

    @Synchronized
    private fun selectRoute() {
        val route = RemoteVideoRoutePolicy.select(
            wanted = wanted,
            lanConnected = mutable.value.lanConnected,
            lanCoolingDown = SystemClock.elapsedRealtime() < lanCooldownUntil,
            cloudReady = cloud.connected.value && cloud.robotOnline.value,
        )
        when (route) {
            "LAN" -> {
                cloud.videoWanted(false)
                if (stream?.isActive != true) launchLan()
            }
            "INTERNET" -> {
                stopStream()
                cloud.videoWanted(true)
                mutable.value = mutable.value.copy(active = "INTERNET", frame = null, detail = "互联网 WebRTC")
            }
            else -> {
                stopStream()
                cloud.videoWanted(false)
                mutable.value = mutable.value.copy(
                    active = "NONE", frame = null,
                    detail = if (wanted) {
                        cloud.status.value.ifBlank { "等待局域网或互联网连接" }
                    } else "",
                )
            }
        }
    }
    @Synchronized
    private fun launchLan() {
        val url = local.savedHost().trimEnd('/') + "/api/v1/camera/stream.mjpg"
        val token = local.cameraToken()
        if (token.isBlank()) return
        streamStartedAt = SystemClock.elapsedRealtime()
        stream = scope.launch(Dispatchers.IO) {
            var count = 0
            try {
                val call = client.newCall(Request.Builder().url(url)
                    .header("Authorization", "Bearer $token").get().build())
                activeCall = call
                call.execute().use { response ->
                    if (response.code != 200) throw IOException("视频 HTTP " + response.code)
                    val input = DataInputStream(BufferedInputStream(
                        requireNotNull(response.body).byteStream(), 64 * 1024))
                    mutable.value = mutable.value.copy(active = "LAN", detail = "MiBot Host 视频已连接（局域网 / Tailscale）")
                    while (isActive && wanted && mutable.value.lanConnected &&
                        local.savedHost() == url.substringBefore("/api/v1/camera/stream.mjpg")) {
                        val boundary = line(input) ?: break
                        if (!boundary.startsWith("--mibot-camera-frame")) continue
                        var size = -1
                        while (true) {
                            val header = line(input) ?: throw IOException("视频帧不完整")
                            if (header.isEmpty()) break
                            if (header.startsWith("Content-Length:", ignoreCase = true))
                                size = header.substringAfter(':').trim().toIntOrNull() ?: -1
                        }
                        if (size !in 1..1_500_000) throw IOException("无效视频帧大小")
                        val bytes = ByteArray(size)
                        input.readFully(bytes)
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bitmap != null) {
                            // A real frame proves the LAN path works; do not keep a previous
                            // failure penalty on the next route decision.
                            lanFailures = 0
                            mutable.value = mutable.value.copy(active = "LAN", frame = bitmap,
                                frameAtMs = SystemClock.elapsedRealtime(), detail = "MiBot Host 视频已连接（局域网 / Tailscale）")
                            count++
                        }
                    }
                }
            } catch (ex: Exception) {
                if (wanted && url.startsWith(local.savedHost().trimEnd('/') + "/api/v1/")) {
                    lanFailures = (lanFailures + 1).coerceAtMost(6)
                    lanCooldownUntil = SystemClock.elapsedRealtime() +
                        RemoteVideoRoutePolicy.cooldownMs(lanFailures)
                    mutable.value = mutable.value.copy(detail = "Host 视频中断，尝试其他链路：" + ex.javaClass.simpleName)
                }
            } finally {
                if (stream === currentCoroutineContext()[Job]) {
                    activeCall = null
                    stream = null
                }
            }
        }
    }

    @Synchronized
    private fun stopStream() {
        activeCall?.cancel(); activeCall = null
        stream?.cancel(); stream = null
        streamStartedAt = 0L
        if (mutable.value.active == "LAN")
            mutable.value = mutable.value.copy(active = "NONE", frame = null)
    }
    private fun line(input: DataInputStream): String? {
        val buffer = java.io.ByteArrayOutputStream()
        while (buffer.size() < 4096) {
            val value = input.read()
            if (value < 0) return null
            if (value == 10) return buffer.toString("ISO-8859-1").trimEnd('\r')
            buffer.write(value)
        }
        throw IOException("视频头超过限制")
    }
}

/**
 * B5-17: route choice and LAN retry backoff, kept pure for JVM tests.
 *
 * The old retry was a fixed 10 s forever, so a Host whose camera token was broken was retried
 * every 10 s while the working internet WebRTC route was only used between retries. The cooldown
 * now doubles up to 60 s, and a successfully decoded frame resets it.
 */
internal object RemoteVideoRoutePolicy {
    const val BASE_COOLDOWN_MS = 10_000L
    const val MAX_COOLDOWN_MS = 60_000L

    fun cooldownMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = (consecutiveFailures - 1).coerceIn(0, 3)
        return (BASE_COOLDOWN_MS shl shift).coerceAtMost(MAX_COOLDOWN_MS)
    }

    fun select(wanted: Boolean, lanConnected: Boolean, lanCoolingDown: Boolean, cloudReady: Boolean): String {
        if (!wanted) return "NONE"
        if (lanConnected && !lanCoolingDown) return "LAN"
        if (cloudReady) return "INTERNET"
        return "NONE"
    }
}
