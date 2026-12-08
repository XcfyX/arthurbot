package dev.mibot.runtime.remote

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class AndroidRemoteControlState(
    val lanConnected: Boolean = false,
    val internetConnected: Boolean = false,
    val activeLink: String = "NONE",
    val holding: Boolean = false,
    val lastAck: String = "",
    val controlError: String = "",
    val telemetry: JSONObject? = null,
    val telemetryAtMs: Long = 0L,
    /** True only when the selected route has a fresh Host sample; transport state is separate. */
    val telemetryFresh: Boolean = false,
) {
    fun esp(): JSONObject? = telemetry?.optJSONObject("data")?.optJSONObject("esp")
    fun body(): JSONObject? = telemetry?.optJSONObject("data")?.optJSONObject("body")
    fun batteryPercent(): Int? = body()?.optDouble("robotBatteryPercent", Double.NaN)
        ?.takeIf { it.isFinite() && it in 0.0..100.0 }?.toInt()
}

/**
 * Single remote control surface over the existing Mi9 Host protocol.
 * LAN uses the HostServer authenticated WebSocket; internet reuses the video Viewer's
 * authenticated Worker socket. Neither client has its own motor implementation.
 */
internal class AndroidRemoteCommands(
    private val scope: CoroutineScope,
    private val pairing: AndroidLanPairing,
    private val cloud: AndroidWebRtcViewer,
) {
    private val client = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS).build()
    private val mutable = MutableStateFlow(AndroidRemoteControlState())
    val state = mutable.asStateFlow()

    @Volatile private var lanSocket: WebSocket? = null
    @Volatile private var lanOpen = false
    private var lanUrl = ""
    private var lanConnecting = false
    private var nextLanAttemptAt = 0L
    private var lastLanTelemetry: JSONObject? = null
    private var lastLanTelemetryAt = 0L
    private var lanOpenedAtMs = 0L
    private var localAck = ""
    private var controlError = ""
    private val pendingHoldIds = LinkedHashMap<String, String>()
    private var activePressRoute = "NONE"
    private var pressLeft = 0
    private var pressRight = 0
    private var pressJob: Job? = null
    private var lastCloudAckRef: JSONObject? = null
    private var lastCloudTelemetryRef: JSONObject? = null

    fun start() = Unit

    @Synchronized fun stop() {
        release()
        lanSocket?.close(1000, "viewer stopped")
        lanSocket = null
        lanOpen = false
        lanConnecting = false
        lanUrl = ""
        nextLanAttemptAt = 0L
        pendingHoldIds.clear()
        controlError = ""
        mutable.value = AndroidRemoteControlState()
    }

    /** Control transport is independent of video/HTTP health probes. Never replay a HOLD on a route change. */
    @Synchronized fun updateNetwork() {
        val targetUrl = pairing.savedHost()
        if (pairing.hostToken().isBlank() || targetUrl.isBlank()) {
            if (lanSocket != null) {
                if (activePressRoute == "LAN") release()
                lanSocket?.close(1000, "LAN unavailable")
                lanSocket = null
            }
            lanOpen = false
            lanConnecting = false
            lanUrl = ""
            lastLanTelemetry = null
            lastLanTelemetryAt = 0L
            lanOpenedAtMs = 0L
            nextLanAttemptAt = 0L
        } else if (lanSocket == null && !lanConnecting &&
            SystemClock.elapsedRealtime() >= nextLanAttemptAt) {
            connectLan(targetUrl)
        } else if (lanUrl != targetUrl) {
            if (activePressRoute == "LAN") release()
            lanSocket?.close(1000, "paired host changed")
            lanSocket = null
            lanOpen = false
            lanConnecting = false
            connectLan(targetUrl)
        }
        val now = SystemClock.elapsedRealtime()
        // A socket can remain open after the phone changes Wi-Fi/Tailscale networks.
        // Control must not keep renewing a press over a path without fresh Host telemetry.
        val lastAlive = maxOf(lanOpenedAtMs, lastLanTelemetryAt)
        if (lanOpen && lastAlive > 0L && now - lastAlive > 10_000L) {
            if (activePressRoute == "LAN") release()
            val stalled = lanSocket
            lanSocket = null
            lanOpen = false
            lanConnecting = false
            lastLanTelemetry = null
            lastLanTelemetryAt = 0L
            lanOpenedAtMs = 0L
            nextLanAttemptAt = now + 1500L
            controlError = "Mi9 Host 遥测超时，正在重连"
            stalled?.cancel()
        }
        val lanTelemetryFresh = lastLanTelemetry?.takeIf {
            lanOpen && now - lastLanTelemetryAt in 0..5000L
        } != null
        val cloudTelemetry = cloud.remoteTelemetry.value
        val cloudFresh = cloudTelemetry != null &&
            now - cloud.telemetryReceivedAtMs.value in 0..5000L
        val cloudOnline = cloud.connected.value && cloud.controlAuthorized.value && cloud.robotOnline.value
        // Transport state and telemetry freshness are different facts. The old status used the
        // freshness test as "connected", so a live Host socket with a 5 s telemetry pause looked
        // offline. The drive route still requires a fresh sample (activeLink stays NONE).
        val links = RemoteLinkSnapshot.project(
            lanOpen = lanOpen,
            lanTelemetryFresh = lanTelemetryFresh,
            cloudOnline = cloudOnline,
            cloudTelemetryFresh = cloudFresh,
        )
        val preferred = links.activeLink
        if (activePressRoute != "NONE" && activePressRoute != preferred) release()
        val ack = cloud.remoteAck.value
        if (ack !== lastCloudAckRef && ack != null) {
            lastCloudAckRef = ack
            if (preferred == "INTERNET") observeAck("INTERNET", ack)
        }
        val selectedTelemetry = when (preferred) {
            "LAN" -> lastLanTelemetry
            "INTERNET" -> cloudTelemetry
            else -> null
        }
        mutable.value = AndroidRemoteControlState(
            lanConnected = links.lanConnected,
            internetConnected = cloudOnline,
            activeLink = preferred,
            holding = activePressRoute != "NONE",
            lastAck = localAck,
            controlError = controlError,
            telemetry = selectedTelemetry,
            telemetryAtMs = if (preferred == "LAN") lastLanTelemetryAt
                else if (preferred == "INTERNET") cloud.telemetryReceivedAtMs.value else 0L,
            telemetryFresh = links.telemetryFresh,
        )
    }

    private fun connectLan(host: String) {
        lanConnecting = true
        lastLanTelemetry = null
        lastLanTelemetryAt = 0L
        lanOpenedAtMs = 0L
        nextLanAttemptAt = SystemClock.elapsedRealtime() + 1500L
        lanUrl = host
        val token = pairing.hostToken()
        val wsUrl = host.replaceFirst("http://", "ws://").trimEnd('/') + "/api/v1/ws"
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@AndroidRemoteCommands) {
                    if (lanSocket !== webSocket) return
                    lanConnecting = false
                    lanOpen = true
                    lanOpenedAtMs = SystemClock.elapsedRealtime()
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                synchronized(this@AndroidRemoteCommands) {
                    if (lanSocket !== webSocket) return
                    when (json.optString("type")) {
                        "TELEMETRY" -> {
                            lastLanTelemetry = json
                            lastLanTelemetryAt = SystemClock.elapsedRealtime()
                            if (controlError == "Mi9 Host 遥测超时，正在重连") controlError = ""
                        }
                        "ACK" -> observeAck("LAN", json)
                        "DRIVER" -> observeDriver(json)
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected(webSocket)
        }
        lanSocket = client.newWebSocket(Request.Builder().url(wsUrl)
            .header("Authorization", "Bearer $token").build(), listener)
    }

    @Synchronized private fun disconnected(ws: WebSocket) {
        if (lanSocket !== ws) return
        if (activePressRoute == "LAN") release()
        lanSocket = null
        lanOpen = false
        lanConnecting = false
        nextLanAttemptAt = SystemClock.elapsedRealtime() + 1500L
        lastLanTelemetry = null
        lastLanTelemetryAt = 0L
        lanOpenedAtMs = 0L
        mutable.value = mutable.value.copy(lanConnected = false)
    }

    fun available(): Boolean = state.value.activeLink != "NONE"

    @Synchronized fun begin(left: Int, right: Int): Boolean {
        if (activePressRoute != "NONE") return false
        val route = state.value.activeLink
        if (route == "NONE" || !send(route, drive(left, right))) return false
        activePressRoute = route
        controlError = ""
        pressLeft = left.coerceIn(-255, 255)
        pressRight = right.coerceIn(-255, 255)
        mutable.value = mutable.value.copy(holding = true)
        pressJob?.cancel()
        pressJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(200L)
                synchronized(this@AndroidRemoteCommands) {
                    if (activePressRoute != route || state.value.activeLink != route ||
                        !send(route, drive(pressLeft, pressRight))) {
                        release()
                    }
                }
                if (activePressRoute != route) break
            }
        }
        return true
    }

    @Synchronized fun move(left: Int, right: Int) {
        if (activePressRoute == "NONE") return
        pressLeft = left.coerceIn(-255, 255)
        pressRight = right.coerceIn(-255, 255)
        // Repeat loop sends the newest held vector; no extra high-frequency work on touch events.
    }

    @Synchronized fun release() {
        val route = activePressRoute
        activePressRoute = "NONE"
        pressJob?.cancel(); pressJob = null
        pendingHoldIds.clear()
        if (route != "NONE") send(route, JSONObject().put("type", "RELEASE"))
        mutable.value = mutable.value.copy(holding = false)
    }

    @Synchronized fun stopRobot(): Boolean {
        release()
        val cmd = JSONObject().put("type", "STOP")
        // A safety STOP is a broadcast, never a single-route attempt. If LAN and INTERNET are both
        // authenticated and in place, both must hear it: the preferred route can be the one that is
        // silently starved or half-open.
        val routes = RemoteStopBroadcast.routes(
            lanLive = lanOpen,
            internetLive = cloud.connected.value && cloud.controlAuthorized.value,
            preferred = state.value.activeLink,
        )
        val results = routes.map { route -> route to send(route, cmd) }
        val delivered = results.any { it.second }
        val failed = results.filterNot { it.second }.map { it.first }
        controlError = when {
            !delivered -> "STOP 未送达任何控制链路"
            failed.isNotEmpty() -> "STOP 已发送，但链路未接受：" + failed.joinToString("、")
            else -> ""
        }
        updateNetwork()
        return delivered
    }

    @Synchronized fun requestReady(): Boolean =
        send(state.value.activeLink, JSONObject().put("type", "FUNCTION")
            .put("name", "REMOTE_READY").put("params", JSONObject()))

    @Synchronized fun resetTrajectory(): Boolean =
        send(state.value.activeLink, JSONObject().put("type", "FUNCTION")
            .put("name", "ODOM_RESET").put("params", JSONObject()))

    @Synchronized fun finiteGoal(command: String): Boolean {
        if (command.isBlank() || command.length > RemoteCommandLimits.FINITE_GOAL_MAX) return false
        return send(state.value.activeLink, JSONObject().put("type", "FUNCTION")
            .put("name", "FINITE_GOAL")
            .put("params", JSONObject().put("command", command)))
    }

    @Synchronized fun textCommand(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > RemoteCommandLimits.TEXT_MAX) return false
        return send(state.value.activeLink, JSONObject().put("type", "TEXT").put("text", clean))
    }

    private fun drive(left: Int, right: Int) =
        JSONObject().put("type", "HOLD")
            .put("left", left.coerceIn(-255, 255)).put("right", right.coerceIn(-255, 255))

    private fun send(route: String, cmd: JSONObject): Boolean {
        if (route == "NONE") return false
        val id = UUID.randomUUID().toString()
        val isHold = cmd.optString("type") == "HOLD"
        if (isHold) {
            pendingHoldIds[id] = route
            // At 200ms cadence, do not retain unbounded IDs after lost ACKs.
            if (pendingHoldIds.size > 32) pendingHoldIds.remove(pendingHoldIds.keys.first())
        }
        val sent = when (route) {
            "INTERNET" -> cloud.sendCommand(cmd, id)
            "LAN" -> {
                if (!lanOpen) false else {
                    val packet = JSONObject().put("v", 1).put("type", "CMD")
                        .put("cmdId", id).put("cmd", cmd).toString()
                    lanSocket?.send(packet) == true
                }
            }
            else -> false
        }
        if (!sent) pendingHoldIds.remove(id)
        return sent
    }

    /**
     * A DRIVER snapshot with a STOP/ESTOP reason means the press is over on the host side.
     * The local renewal loop must stop immediately; otherwise its next HOLD could revive motion
     * after another console's stop. No RELEASE is sent: the host has already ended the press.
     */
    private fun observeDriver(message: JSONObject) {
        val driver = message.optJSONObject("driver") ?: return
        val reason = driver.optString("reason")
        val stopped = reason in RemoteDriverSignal.STOP_REASONS
        if (!RemoteDriverSignal.shouldEndPress(
                granted = driver.optBoolean("granted", false),
                reason = reason,
            )
        ) return
        if (activePressRoute != "NONE" || pressJob != null) {
            pressJob?.cancel(); pressJob = null
            pendingHoldIds.clear()
            activePressRoute = "NONE"
            mutable.value = mutable.value.copy(holding = false)
        }
        if (stopped) controlError = "已被其他端停止"
    }

    private fun observeAck(route: String, message: JSONObject) {
        val heldRoute = pendingHoldIds.remove(message.optString("cmdId"))
        val status = message.optJSONObject("ack")?.optString("status").orEmpty()
        if (heldRoute == route && RemoteHoldAckPolicy.isFailure(status)) {
            // Do not keep streaming commands once Host says the press was refused.
            // Release is still emitted in case an earlier HOLD was accepted.
            val refusal = formatAck(message)
            release()
            controlError = "HOLD 被拒绝：$refusal"
            localAck = refusal
        } else {
            localAck = formatAck(message)
        }
    }

    private fun formatAck(msg: JSONObject): String {
        val ack = msg.optJSONObject("ack") ?: return ""
        val state = ack.optString("status", "UNKNOWN")
        val detail = ack.optString("detail")
        return if (detail.isBlank()) state else "$state · $detail"
    }
}

/** Driver reasons that end the local press: the Host has already applied the safety action. */
internal object RemoteDriverSignal {
    val STOP_REASONS = setOf("STOP", "EMERGENCY_STOP", "HOLD_TIMEOUT", "WS_CLOSED", "IDLE_TIMEOUT")

    /** True when a DRIVER snapshot means this console's local press must end immediately. */
    fun shouldEndPress(granted: Boolean, reason: String): Boolean =
        !granted || reason in STOP_REASONS
}

/**
 * Remote command limits shared with the Android editor.
 *
 * The Host accepts finite goals up to 384 characters (the same bound the ESP Wi-Fi/BLE/USB
 * submit paths enforce). A 176-character client cap silently refused valid multi-step plans.
 */
internal object RemoteCommandLimits {
    const val FINITE_GOAL_MAX = 384
    const val TEXT_MAX = 240
}

/**
 * B5-14: report transport state and telemetry freshness separately.
 *
 * `lanConnected` was derived from a fresh telemetry sample, so an open Host WebSocket with a
 * momentary telemetry pause was shown as offline. The drive route still needs fresh data,
 * which is why `activeLink` remains NONE in that case.
 */
internal data class RemoteLinkState(
    val lanConnected: Boolean,
    val internetConnected: Boolean,
    val activeLink: String,
    val telemetryFresh: Boolean,
)

internal object RemoteLinkSnapshot {
    fun project(
        lanOpen: Boolean,
        lanTelemetryFresh: Boolean,
        cloudOnline: Boolean,
        cloudTelemetryFresh: Boolean,
    ): RemoteLinkState {
        val active = RemoteControlRoutePolicy.select(
            lanSocketOpen = lanTelemetryFresh,
            internetAuthenticatedAndOnline = cloudOnline && cloudTelemetryFresh,
        )
        return RemoteLinkState(
            lanConnected = lanOpen,
            internetConnected = cloudOnline,
            activeLink = active,
            telemetryFresh = when (active) {
                "LAN" -> lanTelemetryFresh
                "INTERNET" -> cloudTelemetryFresh
                else -> false
            },
        )
    }
}

/** The route is a live authenticated transport, not a timer on optional telemetry. */
internal object RemoteControlRoutePolicy {
    fun select(lanSocketOpen: Boolean, internetAuthenticatedAndOnline: Boolean): String = when {
        lanSocketOpen -> "LAN"
        internetAuthenticatedAndOnline -> "INTERNET"
        else -> "NONE"
    }
}

/**
 * Which control routes a safety STOP must be sent on.
 *
 * All live routes are included, not merely the preferred one: a STOP that succeeds on a half-open
 * LAN socket but never reaches the internet path (or vice versa) is a single-point safety failure.
 * Only when nothing is live does it fall back to the old best-effort order, so a just-closed socket
 * is still tried once instead of the button silently doing nothing.
 */
internal object RemoteStopBroadcast {
    fun routes(lanLive: Boolean, internetLive: Boolean, preferred: String): List<String> {
        val live = buildList {
            if (lanLive) add("LAN")
            if (internetLive) add("INTERNET")
        }
        if (live.isNotEmpty()) return live
        return buildList {
            if (preferred != "NONE") add(preferred)
            add(if (preferred == "LAN") "INTERNET" else "LAN")
            add("INTERNET")
        }.distinct()
    }
}

internal object RemoteHoldAckPolicy {
    fun isFailure(status: String): Boolean = status in setOf(
        "REJECTED", "NOT_DRIVER", "FAILED", "UNAUTHORIZED", "RATE_LIMITED", "UNSUPPORTED",
    )
}
