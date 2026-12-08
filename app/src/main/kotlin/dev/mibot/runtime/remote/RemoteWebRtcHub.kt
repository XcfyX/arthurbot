package dev.mibot.runtime.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.IceCandidate
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap

/** WebRTC shares the existing CameraX frame stream and never opens a second camera. */
internal class RemoteWebRtcHub(
    context: Context,
    private val peerConnectionCreator: ((PeerConnectionFactory, PeerConnection.RTCConfiguration, PeerConnection.Observer) -> PeerConnection?)? = null,
    private val onPeerClosed: (String) -> Unit = {},
) {
    private enum class VideoProfile(val width: Int, val height: Int, val fps: Int) {
        HD(1280, 720, 24), SD(854, 480, 24);
        companion object { fun parse(value: String) = entries.firstOrNull { it.wireName == value } }
        val wireName get() = if (this == HD) "720p" else "480p"
    }
    private data class Peer(
        val connection: PeerConnection,
        val send: (String, JSONObject) -> Unit,
        val pendingIce: MutableList<IceCandidate> = mutableListOf(),
        @Volatile var remoteDescriptionSet: Boolean = false,
    )

    private val app = context.applicationContext
    private val lock = Any()
    private val peers = ConcurrentHashMap<String, Peer>()
    private val viewerProfiles = mutableMapOf<String, VideoProfile>()
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var iceServers = emptyList<PeerConnection.IceServer>()
    private var lastFrameNs = 0L
    private var appliedVideoProfile: VideoProfile? = null
    private var pixels = IntArray(0)
    // CameraX's analyzer thread publishes while signalling/teardown threads may release
    // the shared VideoSource. Both paths go through this gate so a frame can never reach
    // a disposed native capturer. Lock order is hub `lock` -> media gate, never reverse.
    private val media = ExclusiveMedia<VideoSource> { source ->
        source.capturerObserver.onCapturerStopped()
        source.dispose()
    }

    fun hasViewers(): Boolean = peers.isNotEmpty()

    fun hasPeer(viewerId: String): Boolean = peers.containsKey(viewerId)

    /** Shared source uses the lowest requested profile so every viewer remains decodable. */
    fun setVideoProfile(viewerId: String, profileName: String): Boolean = synchronized(lock) {
        val profile = VideoProfile.parse(profileName) ?: return@synchronized false
        if (!peers.containsKey(viewerId)) return@synchronized false
        viewerProfiles[viewerId] = profile
        applyVideoProfileLocked()
        true
    }

    fun setIceServers(json: JSONArray?) {
        val parsed = json?.let { array ->
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val urls = item.optJSONArray("urls")?.let { list ->
                        (0 until list.length()).mapNotNull { list.optString(it).takeIf(String::isNotBlank) }
                    } ?: listOfNotNull(item.optString("urls").takeIf(String::isNotBlank))
                    if (urls.isEmpty() || urls.any { !it.matches(Regex("^(stun|stuns|turn|turns):[^\\s]{1,512}$")) }) continue
                    val builder = PeerConnection.IceServer.builder(urls)
                    if (item.has("username")) builder.setUsername(item.optString("username"))
                    if (item.has("credential")) builder.setPassword(item.optString("credential"))
                    add(builder.createIceServer())
                }
            }
        }.orEmpty()
        synchronized(lock) { iceServers = parsed }
    }

    fun acceptOffer(viewerId: String, sdp: String, send: (String, JSONObject) -> Unit) {
        if (viewerId.isBlank() || sdp.length !in 1..64 * 1024) return
        // A renegotiation replaces the old peer. Keep the shared media alive until the new peer
        // is installed; otherwise the cleanup callback can stop CameraX between the two offers.
        closePeer(viewerId, null, releaseWhenEmpty = false, notify = false)
        val current = ensureMedia() ?: return
        val connection = createPeer(viewerId, send) ?: run { releaseMediaIfIdle(); return }
        val peer = Peer(connection, send)
        synchronized(lock) { peers[viewerId] = peer }
        connection.setRemoteDescription(observer(
            onSetSuccess = {
                if (!isCurrent(viewerId, peer)) return@observer
                peer.remoteDescriptionSet = true
                synchronized(peer.pendingIce) { peer.pendingIce.toList().also { peer.pendingIce.clear() } }.forEach(connection::addIceCandidate)
                val videoTransceiver = connection.transceivers.firstOrNull { it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                if (videoTransceiver == null) {
                    limitVideoRate(connection.addTrack(current, listOf("mibot-video")))
                } else {
                    videoTransceiver.sender.setTrack(current, false)
                    videoTransceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                    limitVideoRate(videoTransceiver.sender)
                }
                connection.createAnswer(observer(onCreateSuccess = { answer ->
                    if (!isCurrent(viewerId, peer)) return@observer
                    connection.setLocalDescription(observer(onSetSuccess = {
                        if (isCurrent(viewerId, peer)) send("answer", JSONObject().put("type", "answer").put("sdp", answer.description))
                    }, onFailure = { closePeer(viewerId, peer) }), answer)
                }, onFailure = { closePeer(viewerId, peer) }), MediaConstraints())
            },
            onFailure = { closePeer(viewerId, peer) },
        ), SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    fun addIce(viewerId: String, payload: JSONObject) {
        val peer = peers[viewerId] ?: return
        val candidate = payload.optString("candidate")
        if (candidate.isBlank() || candidate.length > 4096) return
        val ice = IceCandidate(payload.optString("sdpMid").takeIf(String::isNotBlank), payload.optInt("sdpMLineIndex"), candidate)
        if (peer.remoteDescriptionSet) peer.connection.addIceCandidate(ice)
        else synchronized(peer.pendingIce) { if (peer.pendingIce.size < MAX_PENDING_ICE) peer.pendingIce += ice }
    }

    /** Called from CameraX's latest-only preview analyzer; WebRTC performs congestion adaptation. */
    fun publishFrame(bitmap: Bitmap, timestampNs: Long) {
        // The whole frame path is serialised with media teardown. Reading `videoSource`
        // outside the gate is the use-after-free: release could dispose the native source
        // between the read and `onFrameCaptured`.
        media.publish { source ->
            if (peers.isEmpty() || timestampNs - lastFrameNs < FRAME_INTERVAL_NS) return@publish
            lastFrameNs = timestampNs
            val width = bitmap.width and -2
            val height = bitmap.height and -2
            if (width < 2 || height < 2) return@publish
            val size = width * height
            if (pixels.size < size) pixels = IntArray(size)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val buffer = JavaI420Buffer.allocate(width, height)
            var frame: VideoFrame? = null
            try {
                convertToI420(width, height, buffer)
                frame = VideoFrame(buffer, 0, timestampNs)
                source.capturerObserver.onFrameCaptured(frame)
            } catch (_: RuntimeException) {
                // Drop a damaged frame; do not tear down the camera or control channel.
            } finally {
                if (frame == null) buffer.release() else frame.release()
            }
        }
    }

    fun closePeer(viewerId: String) = closePeer(viewerId, null, releaseWhenEmpty = true, notify = true)

    private fun closePeer(viewerId: String, expected: Peer?, releaseWhenEmpty: Boolean = true, notify: Boolean = true) {
        val peer = synchronized(lock) {
            val current = peers[viewerId] ?: return@synchronized null
            if (expected != null && current !== expected) return@synchronized null
            peers.remove(viewerId)
            viewerProfiles.remove(viewerId)
            applyVideoProfileLocked()
            current
        } ?: return
        runCatching { peer.connection.close(); peer.connection.dispose() }
        if (notify) onPeerClosed(viewerId)
        // Check emptiness under the hub lock: a concurrent acceptOffer may already have installed
        // a new peer, and releasing the shared track then would leave that peer with a dead sender.
        if (releaseWhenEmpty) releaseMediaIfIdle()
    }

    fun closeAll() {
        peers.keys.toList().forEach(::closePeer)
        releaseMedia()
        synchronized(lock) {
            factory?.dispose(); factory = null
            egl?.release(); egl = null
        }
    }

    private fun ensureMedia(): VideoTrack? = synchronized(lock) {
        videoTrack?.let { return@synchronized it }
        val eglContext = egl?.eglBaseContext ?: EglBase.create().also { egl = it }.eglBaseContext
        val pcFactory = factory ?: run {
            if (!sdkInitialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
                sdkInitialized = true
            }
            PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglContext))
                .createPeerConnectionFactory().also { factory = it }
        }
        val source = pcFactory.createVideoSource(false)
        source.capturerObserver.onCapturerStarted(true)
        videoSource = source
        media.install(source)
        appliedVideoProfile = null
        applyVideoProfileLocked()
        pcFactory.createVideoTrack("mibot-camera", source).also { track ->
            track.setEnabled(true)
            videoTrack = track
        }
    }

    private fun createPeer(viewerId: String, send: (String, JSONObject) -> Unit): PeerConnection? {
        val servers = synchronized(lock) { iceServers.toList() }.ifEmpty {
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        }
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connectionRef = AtomicReference<PeerConnection?>()
        fun closeCurrent() {
            val connection = connectionRef.get()
            if (connection != null && peers[viewerId]?.connection === connection) closePeer(viewerId)
        }
        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) closeCurrent()
            }
            override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.CLOSED) closeCurrent()
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidate(candidate: IceCandidate) {
                if (peers[viewerId]?.connection === connectionRef.get()) {
                    send("ice", JSONObject().put("candidate", candidate.sdp)
                        .put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex))
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
            override fun onTrack(transceiver: RtpTransceiver) = Unit
        }
        val pcFactory = synchronized(lock) { factory } ?: return null
        return (peerConnectionCreator?.invoke(pcFactory, config, observer)
            ?: if (peerConnectionCreator == null) pcFactory.createPeerConnection(config, observer) else null)
            ?.also(connectionRef::set)
    }

    private fun isCurrent(viewerId: String, peer: Peer): Boolean = peers[viewerId] === peer

    private fun limitVideoRate(sender: org.webrtc.RtpSender) {
        runCatching {
            val parameters = sender.parameters
            parameters.encodings.forEach { encoding ->
                encoding.maxBitrateBps = MAX_VIDEO_BITRATE_BPS
                encoding.maxFramerate = MAX_VIDEO_FPS
            }
            sender.parameters = parameters
        }
    }

    private fun applyVideoProfileLocked() {
        val profile = if (viewerProfiles.values.any { it == VideoProfile.SD }) VideoProfile.SD else VideoProfile.HD
        if (appliedVideoProfile == profile) return
        videoSource?.adaptOutputFormat(profile.width, profile.height, profile.fps)
        appliedVideoProfile = if (videoSource == null) null else profile
    }

    private fun releaseMedia() = synchronized(lock) {
        // The gate owns the native source and the track fed by it. Disposing either directly
        // (as the pre-fix code did) races an in-flight `onFrameCaptured` and leaves the gate
        // pointing at freed memory. The callback runs under the gate, after the handle is
        // cleared, so field state cannot be resurrected by a later publish.
        media.release {
            videoTrack?.dispose(); videoTrack = null
            videoSource = null
            appliedVideoProfile = null
            lastFrameNs = 0L
            viewerProfiles.clear()
        }
    }

    private fun releaseMediaIfIdle() = synchronized(lock) {
        if (peers.isEmpty()) releaseMedia()
    }

    private fun convertToI420(width: Int, height: Int, buffer: JavaI420Buffer) {
        val y = buffer.dataY; val u = buffer.dataU; val v = buffer.dataV
        for (row in 0 until height) for (col in 0 until width) {
            val color = pixels[row * width + col]
            y.put(row * buffer.strideY + col, ((66 * Color.red(color) + 129 * Color.green(color) + 25 * Color.blue(color) + 128 shr 8) + 16).coerceIn(0, 255).toByte())
        }
        for (row in 0 until height step 2) for (col in 0 until width step 2) {
            var red = 0; var green = 0; var blue = 0
            for (dy in 0..1) for (dx in 0..1) {
                val color = pixels[(row + dy) * width + col + dx]
                red += Color.red(color); green += Color.green(color); blue += Color.blue(color)
            }
            red /= 4; green /= 4; blue /= 4
            val indexU = row / 2 * buffer.strideU + col / 2
            val indexV = row / 2 * buffer.strideV + col / 2
            u.put(indexU, ((-38 * red - 74 * green + 112 * blue + 128 shr 8) + 128).coerceIn(0, 255).toByte())
            v.put(indexV, ((112 * red - 94 * green - 18 * blue + 128 shr 8) + 128).coerceIn(0, 255).toByte())
        }
    }

    private fun observer(
        onCreateSuccess: (SessionDescription) -> Unit = {},
        onSetSuccess: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = onCreateSuccess.invoke(description)
        override fun onSetSuccess() = onSetSuccess.invoke()
        override fun onCreateFailure(error: String) = onFailure(error)
        override fun onSetFailure(error: String) = onFailure(error)
    }

    private companion object {
        @Volatile var sdkInitialized = false
        const val MAX_VIDEO_BITRATE_BPS = 2_000_000
        const val MAX_VIDEO_FPS = 30
        const val FRAME_INTERVAL_NS = 41_666_667L
        const val MAX_PENDING_ICE = 128
    }
}
