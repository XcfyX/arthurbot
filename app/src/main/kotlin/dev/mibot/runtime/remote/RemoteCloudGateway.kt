package dev.mibot.runtime.remote

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Network
import dev.mibot.runtime.RobotViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.math.min

internal fun cameraSwitchAuthorized(viewer: String, authenticatedSignalViewers: Set<String>): Boolean =
    RemoteCloudCommandGuard.validViewer(viewer) && viewer in authenticatedSignalViewers

internal fun viewerControlAuthorized(deviceId: String, viewer: String, locallyApprovedViewers: Set<String>): Boolean =
    RemoteCloudCommandGuard.validViewer(viewer) && viewer in locallyApprovedViewersForDevice(locallyApprovedViewers, deviceId)

internal fun locallyApprovedViewersForDevice(stored: Set<String>, deviceId: String): Set<String> =
    stored.filterTo(mutableSetOf()) { it.startsWith("$deviceId:") }.mapTo(mutableSetOf()) { it.substringAfter(':') }

private fun scopedViewer(deviceId: String, viewer: String): String = "$deviceId:$viewer"

internal fun remoteConfigChanged(previous: RemoteCloudConfig?, next: RemoteCloudConfig): Boolean = previous != next

/**
 * B5-19: local approval/revocation storage must stay one state, not two overlapping sets.
 *
 * Re-pairing a previously revoked viewer added the control key back but left the same key in
 * `pending_revoked`. On the next `auth_ok` the gateway replayed that revocation and immediately
 * killed the certificate the operator had just issued. Issuing a certificate now clears the
 * pending revocation for that exact device-scoped viewer.
 */
internal data class ViewerApprovalState(
    val approved: Set<String>,
    val pendingRevoked: Set<String>,
)

internal object ViewerApprovalPolicy {
    fun issue(
        approved: Set<String>,
        pendingRevoked: Set<String>,
        scopedViewer: String,
        allowControl: Boolean,
    ): ViewerApprovalState {
        val controls = approved.toMutableSet()
        if (allowControl) controls += scopedViewer else controls -= scopedViewer
        return ViewerApprovalState(controls, pendingRevoked - scopedViewer)
    }

    fun revoke(
        approved: Set<String>,
        pendingRevoked: Set<String>,
        scopedViewer: String,
    ): ViewerApprovalState = ViewerApprovalState(
        approved - scopedViewer,
        pendingRevoked + scopedViewer,
    )
}

/** Bounds candidates that can arrive before their authenticated viewer's offer. */
internal class PendingRemoteIce(private val maxViewers: Int = 8, private val maxPerViewer: Int = 64) {
    private val byViewer = linkedMapOf<String, MutableList<JSONObject>>()

    @Synchronized fun add(viewer: String, candidate: JSONObject): Boolean {
        if (!RemoteCloudCommandGuard.validViewer(viewer)) return false
        val candidates = byViewer[viewer] ?: run {
            if (byViewer.size >= maxViewers) return false
            mutableListOf<JSONObject>().also { byViewer[viewer] = it }
        }
        if (candidates.size >= maxPerViewer) return false
        candidates += JSONObject(candidate.toString())
        return true
    }

    @Synchronized fun drain(viewer: String): List<JSONObject> = byViewer.remove(viewer)?.toList().orEmpty()
    @Synchronized fun remove(viewer: String) { byViewer.remove(viewer) }
    @Synchronized fun clear() { byViewer.clear() }
}

data class RemoteCloudConfig(val endpoint: String, val deviceId: String) {
    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,80}")
        fun validate(endpoint: String, deviceId: String): RemoteCloudConfig? {
            val uri = runCatching { URI(endpoint) }.getOrNull() ?: return null
            if (endpoint.length > 2048 || !uri.scheme.equals("wss", true) || uri.host.isNullOrBlank() ||
                uri.userInfo != null || uri.rawPath !in listOf("", "/") || uri.rawQuery != null || uri.rawFragment != null ||
                !deviceId.matches(ID)) return null
            return RemoteCloudConfig(endpoint.trimEnd('/'), deviceId)
        }
    }
}

/** Authenticated Worker uplink. It carries the frozen host protocol as its control payload. */
class RemoteCloudGateway(
    private val model: RobotViewModel,
    private val scope: CoroutineScope,
    private val preferences: SharedPreferences = model.getApplication<android.app.Application>().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
    private val client: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).pingInterval(20, TimeUnit.SECONDS).build(),
    private val remoteNetwork: StateFlow<Network?> = MutableStateFlow(null),
) {
    private val mutableState = MutableStateFlow("未配置")
    val state: StateFlow<String> = mutableState
    private val rtc = RemoteWebRtcHub(model.getApplication()) { viewer ->
        synchronized(viewers) { viewers.remove(viewer) }
        model.releaseRemoteCameraIfIdle()
    }
    private val inboundMutex = Mutex()
    private var socket: WebSocket? = null
    private var authenticatedSocket: WebSocket? = null
    private var reconnect: Job? = null
    private var telemetry: Job? = null
    private var closed = false
    private var attempt = 0
    private val viewers = linkedSetOf<String>()
    /** Viewers admitted through authenticated signal offers; camera control is scoped to this set. */
    private val signalViewers = linkedSetOf<String>()
    private val pendingRemoteIce = PendingRemoteIce()
    private var activeNetwork = remoteNetwork.value
    private var networkWatcher: Job? = null

    init {
        networkWatcher = scope.launch {
            remoteNetwork.collect { network ->
                if (network == activeNetwork) return@collect
                activeNetwork = network
                reconnectOnNetworkChange()
            }
        }
    }

    fun saveConfig(endpoint: String, deviceId: String): Boolean {
        val config = RemoteCloudConfig.validate(endpoint.trim(), deviceId.trim()) ?: run { mutableState.value = "配置无效"; return false }
        val changed = remoteConfigChanged(config(), config)
        if (changed) disconnectCurrentSession()
        preferences.edit().putString(KEY_ENDPOINT, config.endpoint).putString(KEY_DEVICE_ID, config.deviceId)
            .remove(LEGACY_KEY_GRANT).apply()
        model.remoteCameraConfigurationChanged(true)
        mutableState.value = if (accessRevoked()) "已撤销全部控制台，需重新配对" else "连接中"
        if (!closed) connect()
        return true
    }
    fun clearConfig() { preferences.edit().remove(KEY_ENDPOINT).remove(KEY_DEVICE_ID).remove(LEGACY_KEY_GRANT)
        .putStringSet(KEY_CONTROL_VIEWERS, emptySet()).putStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet())
        .putBoolean(KEY_ACCESS_REVOKED, false).apply(); rtc.closeAll(); closeSocket(); model.remoteCameraConfigurationChanged(false); model.releaseRemoteCameraIfIdle(); mutableState.value = "未配置" }
    fun devicePublicJwk(): String? = config()?.let { runCatching { RemoteDeviceIdentity(model.getApplication()).publicJwk() }.getOrNull() }
    fun createViewerCertificate(viewerId: String, viewerJwk: String, allowControl: Boolean): String? =
        config()?.let { current ->
            runCatching {
                RemoteDeviceIdentity(model.getApplication()).issueViewerCertificate(
                    current.deviceId, viewerId.trim(), viewerJwk.trim(), allowControl,
                )
            }.getOrNull()?.also {
                val key = scopedViewer(current.deviceId, viewerId.trim())
                val state = ViewerApprovalPolicy.issue(
                    approved = preferences.getStringSet(KEY_CONTROL_VIEWERS, emptySet()).orEmpty(),
                    pendingRevoked = preferences.getStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet()).orEmpty(),
                    scopedViewer = key,
                    allowControl = allowControl,
                )
                preferences.edit()
                    .putStringSet(KEY_CONTROL_VIEWERS, state.approved)
                    .putStringSet(KEY_PENDING_REVOKED_VIEWERS, state.pendingRevoked)
                    .putBoolean(KEY_ACCESS_REVOKED, false).apply()
                // A newly paired/approve viewer is the only thing that re-opens cloud access.
                if (!closed) connect()
            }
        }
    fun revokeViewer(viewerId: String): Boolean {
        val id = viewerId.trim()
        if (!RemoteCloudCommandGuard.validViewer(id)) return false
        val deviceId = config()?.deviceId ?: return false
        val key = scopedViewer(deviceId, id)
        val state = ViewerApprovalPolicy.revoke(
            approved = preferences.getStringSet(KEY_CONTROL_VIEWERS, emptySet()).orEmpty(),
            pendingRevoked = preferences.getStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet()).orEmpty(),
            scopedViewer = key,
        )
        preferences.edit()
            .putStringSet(KEY_CONTROL_VIEWERS, state.approved)
            .putStringSet(KEY_PENDING_REVOKED_VIEWERS, state.pendingRevoked)
            .apply()
        synchronized(signalViewers) { signalViewers.remove(id) }
        pendingRemoteIce.remove(id)
        synchronized(viewers) { viewers.remove(id) }
        rtc.closePeer(id)
        model.releaseRemoteCameraIfIdle()
        authenticatedSocket?.send(JSONObject().put("type", "revoke_viewer").put("viewerId", id).toString())
        return true
    }
    fun savedConfig(): RemoteCloudConfig? = config()
    fun isConfigured(): Boolean = config() != null

    /**
     * Revoke every cloud viewer locally and stop the gateway reconnect loop.
     *
     * The device grant/certificate held by an old viewer is trusted by the Worker for up to 90
     * days, so clearing only the local allow-list would leave the same viewer able to ask again
     * after a transient disconnect.  Marking the gateway revoked makes the next start/connect
     * wait for a newly paired console to issue a fresh viewer certificate.
     */
    fun revokeAllViewerAccess() {
        val deviceId = config()?.deviceId
        val approved = preferences.getStringSet(KEY_CONTROL_VIEWERS, emptySet()).orEmpty()
        val pending = preferences.getStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet()).orEmpty()
        val ids = (approved + pending).mapNotNull { key ->
            val prefix = deviceId?.let { "$it:" }
            when {
                prefix != null && key.startsWith(prefix) -> key.removePrefix(prefix)
                deviceId == null -> key.substringAfter(':')
                else -> null
            }
        }.filter { RemoteCloudCommandGuard.validViewer(it) }.distinct()
        preferences.edit()
            .putStringSet(KEY_CONTROL_VIEWERS, emptySet())
            .putStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet())
            .putBoolean(KEY_ACCESS_REVOKED, true)
            .apply()
        ids.forEach { id ->
            authenticatedSocket?.send(JSONObject().put("type", "revoke_viewer").put("viewerId", id).toString())
            synchronized(signalViewers) { signalViewers.remove(id) }
            pendingRemoteIce.remove(id)
            synchronized(viewers) { viewers.remove(id) }
            rtc.closePeer(id)
        }
        model.releaseRemoteCameraIfIdle()
        disconnectCurrentSession()
        mutableState.value = "已撤销全部控制台，需重新配对"
    }

    private fun accessRevoked(): Boolean = preferences.getBoolean(KEY_ACCESS_REVOKED, false)
    fun hasActiveVideoViewers(): Boolean = rtc.hasViewers()
    fun publishCameraFrame(bitmap: Bitmap, capturedAtMs: Long) { if (rtc.hasViewers()) rtc.publishFrame(bitmap, capturedAtMs * 1_000_000L) }
    fun start() { closed = false
        when {
            config() == null -> mutableState.value = "未配置"
            accessRevoked() -> mutableState.value = "已撤销全部控制台，需重新配对"
            else -> { mutableState.value = "连接中"; connect() }
        }
    }
    fun close() { closed = true; networkWatcher?.cancel(); networkWatcher = null; reconnect?.cancel(); telemetry?.cancel(); reconnect = null; telemetry = null; rtc.closeAll(); closeSocket(); mutableState.value = "已关闭"; client.dispatcher.executorService.shutdown() }

    private fun config() = RemoteCloudConfig.validate(preferences.getString(KEY_ENDPOINT, "").orEmpty(), preferences.getString(KEY_DEVICE_ID, "").orEmpty())
    private fun connect() {
        if (closed || socket != null || accessRevoked()) return
        val c = config() ?: return
        val grant = runCatching { RemoteDeviceIdentity(model.getApplication()).issueGrant(c.deviceId) }.getOrElse {
            mutableState.value = "设备密钥不可用"; return
        }
        socket = clientFor(activeNetwork).newWebSocket(Request.Builder().url(c.endpoint + "/room/" + c.deviceId + "?role=device&deviceId=" + c.deviceId).build(), listener(grant))
    }

    private fun clientFor(network: Network?): OkHttpClient {
        if (network == null) return client
        return client.newBuilder()
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
            })
            .build()
    }

    private fun reconnectOnNetworkChange() {
        disconnectCurrentSession()
        mutableState.value = when {
            config() == null -> "未配置"
            accessRevoked() -> "已撤销全部控制台，需重新配对"
            else -> "连接切换中"
        }
        if (!closed) connect()
    }

    private fun disconnectCurrentSession() {
        reconnect?.cancel(); reconnect = null
        val previous = socket
        socket = null
        authenticatedSocket = null
        telemetry?.cancel(); telemetry = null
        synchronized(viewers) { viewers.clear() }
        synchronized(signalViewers) { signalViewers.clear() }
        pendingRemoteIce.clear()
        rtc.closeAll()
        model.releaseRemoteCameraIfIdle()
        previous?.cancel()
    }
    private fun listener(grant: String) = object : WebSocketListener() {
        private var authenticated = false
        override fun onOpen(ws: WebSocket, response: Response) {
            if (socket !== ws) { ws.cancel(); return }
            mutableState.value = "认证中"
            ws.send(JSONObject().put("type", "auth").put("grant", grant).toString())
            telemetry?.cancel()
            telemetry = scope.launch { while (isActive) { delay(2000); if (authenticated) model.host.cloudTelemetry()?.let { payload -> synchronized(viewers) { viewers.toList() }.forEach { sendTelemetry(ws, it, payload) } } } }
        }
        override fun onMessage(ws: WebSocket, text: String) { scope.launch { inboundMutex.withLock {
            if (socket !== ws) return@withLock
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root?.optString("type") == "auth_ok") {
                authenticated = true; authenticatedSocket = ws; attempt = 0; rtc.setIceServers(root.optJSONArray("iceServers")); mutableState.value = "已连接"
                val deviceId = config()?.deviceId
                preferences.getStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet()).orEmpty().forEach { key ->
                    val prefix = "$deviceId:"
                    if (deviceId != null && key.startsWith(prefix)) ws.send(JSONObject().put("type", "revoke_viewer").put("viewerId", key.removePrefix(prefix)).toString())
                }
            } else if (authenticated && authenticatedSocket === ws) handle(ws, text)
        } } }
        override fun onClosed(ws: WebSocket, code: Int, reason: String) { failed(ws) }
        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { failed(ws) }
    }
    private suspend fun handle(ws: WebSocket, raw: String) {
        if (socket !== ws || authenticatedSocket !== ws) return
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_FRAME_BYTES) return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val keys = root.names()?.let { names -> (0 until names.length()).map { names.getString(it) }.toSet() } ?: return
        if (keys == setOf("type", "viewerId") && root.optString("type") == "viewer_revoked") {
            val id = root.optString("viewerId")
            val deviceId = config()?.deviceId ?: return
            val pending = preferences.getStringSet(KEY_PENDING_REVOKED_VIEWERS, emptySet()).orEmpty().toMutableSet()
            val key = scopedViewer(deviceId, id)
            if (key in pending) { pending.remove(key); preferences.edit().putStringSet(KEY_PENDING_REVOKED_VIEWERS, pending).apply() }
            return
        }
        if (keys == setOf("channel", "kind", "from", "payload") && root.optString("channel") == "signal") {
            val from = root.optString("from")
            val viewer = from.removePrefix("viewer:")
            if (!from.startsWith("viewer:") || !RemoteCloudCommandGuard.validViewer(viewer)) return
            val payload = root.optJSONObject("payload") ?: return
            when (root.optString("kind")) {
                "offer" -> {
                    val sdp = payload.optString("sdp")
                    if (payload.optString("type") != "offer" || sdp.length !in 1..64 * 1024) return
                    if (!model.ensureRemoteCamera()) {
                        pendingRemoteIce.remove(viewer)
                        ws.send(JSONObject().put("channel", "signal").put("kind", "bye").put("to", viewer).put("payload", JSONObject()).toString())
                        return
                    }
                    synchronized(signalViewers) { signalViewers += viewer }
                    val earlyIce = pendingRemoteIce.drain(viewer)
                    rtc.acceptOffer(viewer, sdp) { kind, data ->
                        ws.send(JSONObject().put("channel", "signal").put("kind", kind).put("to", viewer).put("payload", data).toString())
                    }
                    earlyIce.forEach { rtc.addIce(viewer, it) }
                }
                "ice" -> {
                    if (!rtc.hasPeer(viewer) && synchronized(signalViewers) { viewer !in signalViewers }) {
                        pendingRemoteIce.add(viewer, payload)
                    } else rtc.addIce(viewer, payload)
                }
                "bye" -> { synchronized(signalViewers) { signalViewers.remove(viewer) }; pendingRemoteIce.remove(viewer); rtc.closePeer(viewer) }
                "camera" -> {
                    if (payload.optString("action") != "switch" ||
                        !synchronized(signalViewers) { cameraSwitchAuthorized(viewer, signalViewers) }) return
                    model.switchRemoteCamera { success, facing ->
                        val ack = JSONObject().put("action", "switch").put("success", success).put("facing", facing)
                        ws.send(JSONObject().put("channel", "signal").put("kind", "camera_ack").put("to", viewer).put("payload", ack).toString())
                    }
                }
                "video_profile" -> {
                    if (payload.length() != 1 || !payload.has("profile") ||
                        !synchronized(signalViewers) { viewer in signalViewers }) return
                    val profile = payload.optString("profile")
                    if (!rtc.setVideoProfile(viewer, profile)) return
                    ws.send(JSONObject().put("channel", "signal").put("kind", "video_profile_ack")
                        .put("to", viewer).put("payload", JSONObject().put("profile", profile)).toString())
                }
            }
            return
        }
        // An authenticated viewer subscribes without issuing a fake movement command.
        // Worker validates the viewer's control scope; device also checks Mi9's approved list.
        if (keys == setOf("channel", "kind", "from", "payload") &&
            root.optString("channel") == "control" &&
            root.optString("kind") == "subscribe") {
            val from = root.optString("from")
            val viewer = from.removePrefix("viewer:")
            if (!from.startsWith("viewer:") || !RemoteCloudCommandGuard.validViewer(viewer) ||
                root.optJSONObject("payload")?.length() != 0) return
            val deviceId = config()?.deviceId ?: return
            if (!viewerControlAuthorized(deviceId, viewer, preferences.getStringSet(KEY_CONTROL_VIEWERS, emptySet()).orEmpty())) return
            val newlySubscribed = synchronized(viewers) { viewers.add(viewer) }
            if (newlySubscribed) model.host.cloudTelemetry()?.let { sendTelemetry(ws, viewer, it) }
            return
        }
        if (keys != setOf("channel", "kind", "requestId", "from", "payload") ||
            root.optString("channel") != "control" || root.optString("kind") != "command") return
        val requestId = root.optString("requestId"); val from = root.optString("from"); val viewer = from.removePrefix("viewer:")
        if (!from.startsWith("viewer:") || !RemoteCloudCommandGuard.validRequestId(requestId) || !RemoteCloudCommandGuard.validViewer(viewer)) return
        val payload = root.optJSONObject("payload") ?: return
        val deviceId = config()?.deviceId ?: return
        if (!viewerControlAuthorized(deviceId, viewer, preferences.getStringSet(KEY_CONTROL_VIEWERS, emptySet()).orEmpty())) return
        if (!RemoteCloudCommandGuard.allow(viewer)) return
        synchronized(viewers) { viewers += viewer }
        model.host.cloudDispatch("cloud:$viewer", "cloud:$viewer", payload.toString()) { ack ->
            val ackObject = runCatching { JSONObject(ack) }.getOrNull() ?: return@cloudDispatch
            ackObject.put("requestId", requestId)
            ws.send(JSONObject().put("channel", "control").put("kind", "ack").put("to", viewer).put("payload", ackObject).toString())
        }
    }
    private fun sendTelemetry(ws: WebSocket, viewer: String, payload: String) {
        val objectPayload = runCatching { JSONObject(payload) }.getOrNull() ?: return
        ws.send(JSONObject().put("channel", "control").put("kind", "telemetry").put("to", viewer).put("payload", objectPayload).toString())
    }
    private fun failed(ws: WebSocket) {
        if (socket !== ws) return
        socket = null; authenticatedSocket = null; telemetry?.cancel(); telemetry = null
        synchronized(viewers) { viewers.clear() }
        synchronized(signalViewers) { signalViewers.clear() }
        pendingRemoteIce.clear()
        rtc.closeAll()
        model.releaseRemoteCameraIfIdle()
        if (!closed && !accessRevoked()) { mutableState.value = "重连中"; val delayMs = min(60_000L, 1_000L shl min(attempt++, 6)); reconnect?.cancel(); reconnect = scope.launch { delay(delayMs); reconnect = null; connect() } }
    }
    private fun closeSocket() { socket?.close(1000, "shutdown"); socket = null; authenticatedSocket = null; telemetry?.cancel(); telemetry = null; synchronized(viewers) { viewers.clear() }; synchronized(signalViewers) { signalViewers.clear() }; pendingRemoteIce.clear(); rtc.closeAll() }
    private companion object { const val PREFERENCES = "mibot-cloud-remote"; const val KEY_ENDPOINT = "endpoint"; const val KEY_DEVICE_ID = "device_id"; const val KEY_CONTROL_VIEWERS = "control_viewers"; const val KEY_PENDING_REVOKED_VIEWERS = "pending_revoked_viewers"; const val KEY_ACCESS_REVOKED = "access_revoked"; const val LEGACY_KEY_GRANT = "device_grant"; const val MAX_FRAME_BYTES = 24 * 1024 }
}
