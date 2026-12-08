package dev.mibot.runtime.remote

import android.content.Context
import android.view.SurfaceView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android video receiver for the existing Worker + Mi9 WebRTC signaling protocol. */
internal class AndroidWebRtcViewer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val identity: AndroidViewerIdentity,
    private val credentials: () -> Triple<String, String, String>?,
) {
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val mutableConnected = MutableStateFlow(false)
    val connected = mutableConnected.asStateFlow()
    private val mutableControlAuthorized = MutableStateFlow(false)
    val controlAuthorized = mutableControlAuthorized.asStateFlow()
    private val mutableRemoteTelemetry = MutableStateFlow<JSONObject?>(null)
    val remoteTelemetry = mutableRemoteTelemetry.asStateFlow()
    private val mutableTelemetryReceivedAtMs = MutableStateFlow(0L)
    val telemetryReceivedAtMs = mutableTelemetryReceivedAtMs.asStateFlow()
    private val mutableRemoteAck = MutableStateFlow<JSONObject?>(null)
    val remoteAck = mutableRemoteAck.asStateFlow()
    // Signaling authenticated to Worker does not prove the robot is online.
    private val mutableRobotOnline = MutableStateFlow(false)
    val robotOnline = mutableRobotOnline.asStateFlow()
    private val mutableStatus = MutableStateFlow("互联网未连接")
    val status = mutableStatus.asStateFlow()

    private val egl by lazy { EglBase.create() }
    private val pcFactory by lazy {
        synchronized(AndroidWebRtcViewer::class.java) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
                initialized = true
            }
        }
        PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .createPeerConnectionFactory()
    }
    @Volatile private var socket: WebSocket? = null
    @Volatile private var peer: PeerConnection? = null
    @Volatile private var videoTrack: VideoTrack? = null
    @Volatile private var renderer: SurfaceViewRenderer? = null
    private var remoteDescriptionReady = false
    private val earlyIce = mutableListOf<IceCandidate>()
    private var desiredOnline = false
    private var wantsVideo = false
    private var retryJob: Job? = null
    private var videoRetryJob: Job? = null
    private val inboundMutex = Mutex()
    private var retryMs = 1000L
    private var explicitOfflineEvents = false
    private var iceServers = listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())

    fun start() {
        desiredOnline = true
        if (socket == null) connect()
    }
    fun stop() {
        desiredOnline = false; wantsVideo = false
        retryJob?.cancel(); retryJob = null
        videoRetryJob?.cancel(); videoRetryJob = null
        socket?.close(1000, "viewer stopped"); socket = null
        mutableConnected.value = false
        mutableControlAuthorized.value = false
        mutableRemoteTelemetry.value = null
        mutableRemoteAck.value = null
        mutableTelemetryReceivedAtMs.value = 0L
        mutableRobotOnline.value = false
        retryMs = 1000L
        explicitOfflineEvents = false
        closePeer()
        mutableStatus.value = "互联网未连接"
    }

    /** Retry explicitly without discarding the saved viewer certificate or LAN pairing. */
    fun retryNow() {
        if (mutableConnected.value) return
        retryJob?.cancel(); retryJob = null
        socket?.cancel(); socket = null
        desiredOnline = true
        retryMs = 1000L
        connect()
    }
    fun videoWanted(value: Boolean) {
        if (wantsVideo == value) return
        wantsVideo = value
        if (!value) {
            sendSignal("bye", JSONObject())
            closePeer()
        } else if (mutableConnected.value) startOffer()
    }
    /** Reuse the *authenticated video signaling socket* for Host control; no second cloud session. */
    fun sendCommand(command: JSONObject, cmdId: String = java.util.UUID.randomUUID().toString()): Boolean {
        if (!mutableConnected.value || !mutableControlAuthorized.value) return false
        val wire = JSONObject().put("channel", "control").put("kind", "command")
            .put("requestId", cmdId)
            .put("payload", JSONObject().put("v", 1).put("cmdId", cmdId).put("cmd", command))
        return socket?.send(wire.toString()) == true
    }

    fun createRenderer(context: Context): SurfaceViewRenderer {
        val view = SurfaceViewRenderer(context)
        view.init(egl.eglBaseContext, null)
        view.setEnableHardwareScaler(true)
        view.setMirror(false)
        renderer = view
        videoTrack?.addSink(view)
        return view
    }
    fun detachRenderer(view: SurfaceViewRenderer) {
        if (renderer === view) {
            videoTrack?.removeSink(view)
            renderer = null
        }
        view.release()
    }

    private fun connect() {
        if (!desiredOnline || socket != null) return
        val (endpoint, deviceId, certificate) = credentials() ?: run {
            mutableConnected.value = false; mutableStatus.value = "互联网未配置"; return
        }
        if (!endpoint.startsWith("wss://") || !deviceId.matches(Regex("[A-Za-z0-9_-]{1,80}")) || certificate.isBlank()) {
            mutableStatus.value = "互联网凭证无效"; return
        }
        mutableStatus.value = "互联网连接中"
        val url = endpoint.trimEnd('/') + "/room/" + deviceId + "?role=viewer&deviceId=" +
            deviceId + "&peerId=" + identity.viewerId
        val ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                scope.launch { inboundMutex.withLock { handle(webSocket, text, deviceId, certificate) } }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                failed(webSocket, if (code == 4403 || code == 4401) "互联网授权被拒绝，请在局域网重新获取授权" else null,
                    stopRetry = code == 4403 || code == 4401)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failed(webSocket, when (response?.code) {
                    404 -> "Worker 未登记此机器人公钥或地址错误"
                    403, 401 -> "Worker 拒绝连接授权"
                    else -> "互联网断开：${t.javaClass.simpleName}"
                }, stopRetry = response?.code == 401 || response?.code == 403 || response?.code == 404)
            }
        })
        socket = ws
    }
    private fun failed(ws: WebSocket, detail: String? = null, stopRetry: Boolean = false) {
        if (socket !== ws) return
        socket = null
        mutableConnected.value = false
        mutableControlAuthorized.value = false
        mutableRobotOnline.value = false
        mutableRemoteTelemetry.value = null
        mutableTelemetryReceivedAtMs.value = 0L
        mutableRemoteAck.value = null
        explicitOfflineEvents = false
        videoRetryJob?.cancel(); videoRetryJob = null
        closePeer()
        mutableStatus.value = detail ?: "互联网断开 · 自动重连"
        if (stopRetry) {
            retryJob?.cancel(); retryJob = null
            desiredOnline = false
            return
        }
        if (desiredOnline && retryJob?.isActive != true) retryJob = scope.launch {
            delay(retryMs)
            retryMs = (retryMs * 2).coerceAtMost(15000L)
            retryJob = null
            connect()
        }
    }
    private fun handle(ws: WebSocket, text: String, deviceId: String, certificate: String) {
        if (socket !== ws) return
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (root.optString("type")) {
            "auth_challenge" -> {
                val challenge = root.optString("challenge")
                val proof = runCatching { identity.signChallenge(challenge, deviceId) }.getOrNull() ?: return
                ws.send(JSONObject().put("type", "auth_viewer").put("challenge", challenge)
                    .put("certificate", certificate).put("proof", proof).toString())
                return
            }
            "auth_ok" -> {
                val scopes = root.optJSONArray("scopes")
                if (scopes == null || !(0 until scopes.length()).any { scopes.optString(it) == "signal" }) {
                    mutableStatus.value = "互联网缺少视频权限"; ws.close(4403, "scope"); return
                }
                mutableControlAuthorized.value =
                    (0 until scopes.length()).any { scopes.optString(it) == "control" }
                iceServers = readIceServers(root.optJSONArray("iceServers"))
                explicitOfflineEvents = root.optInt("wanProtocol", 1) >= 2
                mutableConnected.value = true
                if (mutableControlAuthorized.value) {
                    ws.send(JSONObject().put("channel", "control").put("kind", "subscribe")
                        .put("payload", JSONObject()).toString())
                }
                mutableStatus.value = "互联网服务已认证 · 等待机器人"
                retryMs = 1000L
                if (wantsVideo) startOffer()
                return
            }
        }
        if (!mutableConnected.value) return
        if (root.optString("channel") == "control") {
            when (root.optString("kind")) {
                "telemetry" -> {
                    val value = root.optJSONObject("payload") ?: return
                    if (value.optString("type") == "TELEMETRY") {
                        mutableRemoteTelemetry.value = value
                        mutableTelemetryReceivedAtMs.value = android.os.SystemClock.elapsedRealtime()
                        mutableRobotOnline.value = true
                    }
                }
                "ack" -> root.optJSONObject("payload")?.let { mutableRemoteAck.value = it }
            }
            return
        }
        if (root.optString("channel") != "signal") return
        val payload = root.optJSONObject("payload") ?: JSONObject()
        when (root.optString("kind")) {
            "ready" -> {
                if (mutableControlAuthorized.value) {
                    ws.send(JSONObject().put("channel", "control").put("kind", "subscribe")
                        .put("payload", JSONObject()).toString())
                }
                mutableRobotOnline.value = true
                mutableStatus.value = "机器人互联网在线"
                if (wantsVideo && peer == null) startOffer()
            }
            "answer" -> {
                mutableRobotOnline.value = true
                val rtc = peer ?: return
                if (payload.optString("type") != "answer") return
                rtc.setRemoteDescription(observer(onSuccess = {
                    remoteDescriptionReady = true
                    earlyIce.toList().also { earlyIce.clear() }.forEach(rtc::addIceCandidate)
                }), SessionDescription(SessionDescription.Type.ANSWER, payload.optString("sdp")))
            }
            "ice" -> {
                val candidate = payload.optString("candidate")
                if (candidate.isBlank() || candidate.length > 4096) return
                val ice = IceCandidate(payload.optString("sdpMid"), payload.optInt("sdpMLineIndex"), candidate)
                if (remoteDescriptionReady) peer?.addIceCandidate(ice) else if (earlyIce.size < 64) earlyIce += ice
            }
            "bye" -> {
                closePeer()
                if (!explicitOfflineEvents) {
                    // Old deployed Workers used bye both for camera closing and Mi9
                    // disconnection. Keep conservative compatibility until upgraded.
                    mutableRobotOnline.value = false
                    mutableStatus.value = "旧版 Worker 视频结束或设备离线 · 请升级 Worker"
                } else {
                    // Protocol v2 separates video closure from the Mi9 uplink.
                    mutableStatus.value = "设备视频暂不可用 · 互联网控制仍可用"
                    if (wantsVideo && mutableConnected.value && mutableRobotOnline.value) {
                        scope.launch {
                            delay(6000L)
                            if (wantsVideo && mutableConnected.value && mutableRobotOnline.value && peer == null) startOffer()
                        }
                    }
                }
            }
            "offline" -> {
                mutableRobotOnline.value = false
                mutableRemoteTelemetry.value = null
                mutableTelemetryReceivedAtMs.value = 0L
                closePeer()
                mutableStatus.value = "小米 9 互联网离线 · 等待自动恢复"
            }
        }
    }
    private fun readIceServers(json: JSONArray?): List<PeerConnection.IceServer> {
        val parsed = buildList {
            if (json != null) for (i in 0 until json.length()) {
                val item = json.optJSONObject(i) ?: continue
                val urls = item.optJSONArray("urls")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                } ?: listOfNotNull(item.optString("urls").takeIf(String::isNotBlank))
                if (urls.isEmpty() || urls.any { !it.startsWith("stun:") && !it.startsWith("turn:") &&
                    !it.startsWith("stuns:") && !it.startsWith("turns:") }) continue
                val server = PeerConnection.IceServer.builder(urls)
                if (item.has("username")) server.setUsername(item.optString("username"))
                if (item.has("credential")) server.setPassword(item.optString("credential"))
                add(server.createIceServer())
            }
        }
        return parsed.ifEmpty { listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()) }
    }
    private fun startOffer() {
        if (!wantsVideo || !mutableConnected.value || peer != null) return
        val rtc = pcFactory.createPeerConnection(PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED) {
                    retryVideoNegotiation("视频连接失败，正在重试")
                }
            }
            override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                if (state == PeerConnection.PeerConnectionState.CONNECTED) mutableStatus.value = "互联网视频已连接"
                if (state == PeerConnection.PeerConnectionState.FAILED) retryVideoNegotiation("互联网视频连接失败，正在重试")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidate(candidate: IceCandidate) {
                sendSignal("ice", JSONObject().put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex))
            }
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
                attachTrack(receiver.track() as? VideoTrack)
            }
            override fun onTrack(transceiver: RtpTransceiver) { attachTrack(transceiver.receiver.track() as? VideoTrack) }
        }) ?: run { mutableStatus.value = "无法创建 WebRTC 连接"; return }
        peer = rtc; remoteDescriptionReady = false; earlyIce.clear()
        rtc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)?.setDirection(
            RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        rtc.createOffer(observer(onCreate = { sdp ->
            rtc.setLocalDescription(observer(onSuccess = {
                sendSignal("offer", JSONObject().put("type", "offer").put("sdp", sdp.description))
            }), sdp)
        }), MediaConstraints())
    }
    @Synchronized
    private fun attachTrack(track: VideoTrack?) {
        if (track == null || track === videoTrack) return
        renderer?.let { videoTrack?.removeSink(it) }
        videoTrack = track
        renderer?.let(track::addSink)
        mutableRobotOnline.value = true
        mutableStatus.value = "互联网视频已接收"
    }

    @Synchronized
    private fun closePeer() {
        renderer?.let { videoTrack?.removeSink(it) }
        videoTrack = null; remoteDescriptionReady = false; earlyIce.clear()
        peer?.close(); peer?.dispose(); peer = null
    }

    /**
     * B5-18: an SDP create/set failure used to only change the status text. The broken peer stayed
     * installed, `startOffer()` kept returning because `peer != null`, and the viewer could never
     * recover until the socket or route was recreated. Tear the peer down and retry once the
     * session is still wanted.
     */
    @Synchronized
    private fun retryVideoNegotiation(reason: String) {
        mutableStatus.value = reason
        closePeer()
        if (videoRetryJob?.isActive == true) return
        if (!ViewerNegotiationPolicy.shouldRetry(
                wantsVideo = wantsVideo,
                connected = mutableConnected.value,
                robotOnline = mutableRobotOnline.value,
                peerPresent = peer != null,
            )
        ) return
        videoRetryJob = scope.launch {
            delay(1_500L)
            videoRetryJob = null
            if (ViewerNegotiationPolicy.shouldRetry(
                    wantsVideo = wantsVideo,
                    connected = mutableConnected.value,
                    robotOnline = mutableRobotOnline.value,
                    peerPresent = peer != null,
                )
            ) startOffer()
        }
    }
    private fun sendSignal(kind: String, payload: JSONObject) {
        if (mutableConnected.value) socket?.send(JSONObject().put("channel", "signal")
            .put("kind", kind).put("payload", payload).toString())
    }
    private fun observer(onCreate: (SessionDescription) -> Unit = {}, onSuccess: () -> Unit = {}): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = onCreate(description)
            override fun onSetSuccess() = onSuccess()
            override fun onCreateFailure(error: String) = retryVideoNegotiation("视频协商失败：$error")
            override fun onSetFailure(error: String) = retryVideoNegotiation("视频协商失败：$error")
        }

    private companion object { @Volatile var initialized = false }
}

/** B5-18: retry only when the viewer still wants video and the signalling/robot session is alive. */
internal object ViewerNegotiationPolicy {
    fun shouldRetry(wantsVideo: Boolean, connected: Boolean, robotOnline: Boolean, peerPresent: Boolean): Boolean =
        wantsVideo && connected && robotOnline && !peerPresent
}
