package dev.mibot.runtime.esp

import dev.mibot.core.body.EspLinkPolicy
import dev.mibot.core.body.EspLocalEndpoint
import dev.mibot.core.body.EspSessionTicket
import dev.mibot.core.ble.EspBleProtocol
import dev.mibot.core.ble.EspClearStopPolicy
import dev.mibot.runtime.platform.EspHotspotSubnet
import dev.mibot.core.link.EspLinkProtocol
import dev.mibot.core.link.LinkCloseStopPolicy
import dev.mibot.core.link.LatchClearRules
import dev.mibot.core.link.LatchClearVerdict
import dev.mibot.core.link.LinkSessionFence
import dev.mibot.core.link.RobotSnapshot
import dev.mibot.core.link.RobotStateParser
import dev.mibot.core.link.RobotMainApiParser
import dev.mibot.core.link.RobotStateResult
import dev.mibot.core.link.RobotStateStore
import dev.mibot.core.link.TaskRecord
import dev.mibot.core.link.TrajectoryPoint
import dev.mibot.core.link.PowerHistoryPoint
import dev.mibot.core.motion.CountGoalIdentity
import android.content.Context
import android.net.Network
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.*
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

data class EspWifiState(
    val connection: String = "DISCONNECTED", val endpoint: String = "", val error: String = "",
    val socketFailure: String = "",
    val firmware: String = "UNKNOWN", val ip: String = "UNKNOWN", val owner: String = "UNKNOWN",
    val ble: String = "UNKNOWN", val counts: List<Long> = emptyList(), val pwm: List<Int> = emptyList(),
    val enabled: Boolean = false, val armed: Boolean = false, val boot: Long = 0,
    val receivedAt: Long = 0, val samples: Long = 0, val stopAck: String = "NOT_SENT",
    /**
     * When the last authoritative robot snapshot (`/api/odom`, `/api/power`, `/api/imu`) arrived.
     * `receivedAt` only moves on an `/api/status` reply, and exploration never polls that endpoint,
     * so a healthy Wi-Fi link whose heartbeat ACKs lagged looked permanently stale and the STOP
     * proof could never be made (2026-12-05: telemetryAgeMs parked at ~2.1 s forever). This is the
     * freshness of live telemetry, not of the control snapshot.
     */
    val lastRobotAtMs: Long = 0,
    /** Session generation of this snapshot; a reconnect or transport switch starts a new one. */
    val linkGeneration: Long = 0,
    /** Generation in which the last explicit STOP/ESTOP was requested; 0 = none in this session. */
    val stopGeneration: Long = 0,
    /** Generation whose STOP acknowledgement the snapshot carries; 0 = no acknowledgement. */
    val stopAckGeneration: Long = 0,
    /** A requested STOP has no proof in the current session yet; it is replayed after reconnect. */
    val stopOwed: Boolean = false,
    val discovered: List<String> = emptyList(), val session: Long = 0,
    val espAt: Long = 0, val fault: Boolean = false, val motionPermit: Boolean = false,
    val watchdogExpired: Boolean = false,
    val speedAvailable: Boolean = false, val speedHealthy: Int = 0,
    val manualPwmMode: Boolean = true, val manualPwmCeiling: Int = 255,
    val statusResult: String = "NOT_REQUESTED", val roundTripMs: Long? = null,
    val controlAckAtMs: Long = 0, val reconnectAttempts: Int = 0, val nextRetryAtMs: Long = 0,
    /** Firmware e-stop latch, from `/api/status` `estop` (absent = unknown, never "not latched"). */
    val estopLatched: Boolean? = null, val estopLatchReason: String = "UNKNOWN",
    /** Batch-1 latch attribution (`estop.reason/seq/source/atMs`); null when not reported. */
    val estopReason: String? = null, val latchSeq: Long? = null,
    val latchSource: String? = null, val latchAtMs: Long? = null,
    /** Result of the last explicit CLEARSTOP: NOT_SENT / PENDING / STOPCLEARED / NO_LATCH / reason. */
    val estopClearResult: String = "NOT_SENT",
    /** The socket is open but the radio went quiet: probes continue and nothing here may drive. */
    val linkHold: Boolean = false,
    val discoveryRunning: Boolean = false, val discoveryError: String = "",
    /** The ESP's own safety epoch, from telemetry: a hand-over must not regress it. */
    val espEpoch: Long = 1, val ownerSession: Long = 0, val stopCounter: Long? = null,
    /**
     * This client holds the ESP motion session. Set only from an acknowledged TAKEOVER
     * and cleared on STOP, RELEASE and every disconnect, so the dual-link coordinator never has to
     * infer ownership from a request it merely sent.
     */
    val motionOwned: Boolean = false,
    /**
     * Latest firmware `hil` flag. `null` means the board did not say, which is not "not HIL": the
     * supervised-trial gates treat unknown as unusable rather than as permission.
     */
    val hil: Boolean? = null,
    /** Closed-loop measurements the firmware already reports; empty when it does not report them. */
    val measuredCps: List<Double> = emptyList(), val targetCps: List<Double> = emptyList(),
    /** Per-wheel speed fault tokens, four entries or empty (never a partial list). */
    val speedFault: List<String> = emptyList(),
    /**
     * Firmware `speedFields.disabled[4]`: the wheels the speed layer holds at zero. Four entries or
     * empty; a partial array is dropped rather than paired with the wrong wheel.
     */
    val wheelDisabled: List<Boolean> = emptyList(),
    /**
     * STATUS `wheelMask`: bit 0..3 = LF, LR, RF, RR, a set bit means that wheel is out of service.
     * This is the USER's mask and the only wheel-disable authority the App may send back.
     */
    val wheelMask: Int = 0,
    /** STATUS `degraded`: the firmware's own statement that it is running on fewer than four wheels. */
    val degraded: Boolean = false,
    /**
     * STATUS `autoSuspect`: the shadow monitor's suspicion bitmask. A report only — it grants no
     * authority, so the App shows it as a hint and never turns it into a mask/stop action.
     */
    val autoSuspect: Int = 0,
    /** False when the board did not report a mask (older firmware / non-STATUS link). */
    val wheelMaskKnown: Boolean = false,
    /** Receipt of the last `WHEELMASK` frame: NOT_SENT, WHEELMASK_OK, or WHEELMASK_REJECTED:<reason>. */
    val wheelModeResult: String = "NOT_SENT",
    /**
     * WP-C2 stop/goal attribution from STATUS. All optional: an older firmware (or a link that does
     * not report them) leaves them null, and null stays distinguishable from 0/"NONE".
     *
     * `firmwareBootId` is the random 32-bit `bootId` (C1), not the encoder boot used for epochs.
     */
    val firmwareBootId: Long? = null,
    val activeGoalId: Long? = null,
    val lastFinishedGoalId: Long? = null,
    val lastGoalSuccess: Boolean? = null,
    val lastGoalReason: String? = null,
    val lastStopPath: String? = null,
    val lastStopOrigin: String? = null,
    val lastStopDetail: String? = null,
)

/**
 * Host-testable route gates for the ESP Wi-Fi transport.
 *
 * `WAITING_ROUTE` is deliberately distinct from `CONNECTING`: with no Wi-Fi route the client is
 * not dialing anything, it is waiting for Android's route Network to arrive. A restore probe must
 * ask the network controller to refresh rather than pretend to connect.
 */
internal object EspWifiRouteGate {
    const val WAITING_ROUTE = "WAITING_ROUTE"

    internal enum class RestoreAction { NONE, OPEN, REQUEST_ROUTE }

    fun restoreAction(
        desired: Boolean,
        connected: Boolean,
        connectionJobActive: Boolean,
        controlOpen: Boolean,
        hasRoute: Boolean,
    ): RestoreAction {
        if (!desired || connected || connectionJobActive || controlOpen) return RestoreAction.NONE
        return if (hasRoute) RestoreAction.OPEN else RestoreAction.REQUEST_ROUTE
    }
}

/** Immutable UI projection of firmware-authoritative, read-only robot state. */
data class EspRobotState(
    val snapshot: RobotSnapshot? = null,
    val trajectory: List<TrajectoryPoint> = emptyList(),
    val powerHistory: List<PowerHistoryPoint> = emptyList(),
    val tasks: List<TaskRecord> = emptyList(),
    val trajectoryEstimated: Boolean = true,
    val trajectoryTruncated: Boolean = false,
    val trajectoryOriginId: Long? = null,
    val stale: Boolean = false,
    val staleReason: String? = null,
    val lastSuccessAtMs: Long? = null,
    val lastError: RobotStateResult<*>? = null,
)

/** 标定写入/复位操作的板端回执；只有 ok=true 时调用方才可提交本地草稿。 */
data class EspCalibrationOutcome(
    val ok: Boolean,
    val reason: String,
)

internal object CalibrationSequenceRunner {
    val WHEELS = listOf("LF", "LR", "RF", "RR")

    suspend fun saveAll(
        cpr: List<Int>,
        diameterMm: List<Int>,
        compensationPermille: List<Int>,
        asserted: Boolean,
        closedLoop: Boolean,
        sendWheel: suspend (wheel: String, cpr: Int, diameterMm: Int, compensationPermille: Int, asserted: Boolean) -> EspCalibrationOutcome,
        sendMode: suspend (closedLoop: Boolean) -> EspCalibrationOutcome,
        refreshGate: () -> Unit,
    ): EspCalibrationOutcome {
        if (cpr.size != 4 || diameterMm.size != 4 || compensationPermille.size != 4) {
            return EspCalibrationOutcome(false, "INVALID_WHEEL_COUNT")
        }
        for (i in WHEELS.indices) {
            val wheel = WHEELS[i]
            val outcome = sendWheel(wheel, cpr[i], diameterMm[i], compensationPermille[i], asserted)
            if (!outcome.ok) {
                refreshGate()
                return EspCalibrationOutcome(false, "$wheel:${outcome.reason}")
            }
        }
        val modeOutcome = sendMode(closedLoop)
        refreshGate()
        return if (modeOutcome.ok) modeOutcome
        else EspCalibrationOutcome(false, "MODE:${modeOutcome.reason}")
    }

    suspend fun resetAll(
        sendReset: suspend () -> EspCalibrationOutcome,
        refreshGate: () -> Unit,
    ): EspCalibrationOutcome {
        val outcome = sendReset()
        refreshGate()
        return outcome
    }
}

/**
 * Manual diagnostic transport; never connected to Brain or autonomous BodyService.
 *
 * It is also the production [EspCountGoalControl]: the count-goal frame transport already speaks the
 * frozen W1 grammar and correlates replies by sequence, and this class is the piece that actually
 * forwards a frame to the control socket and routes the socket's reply back. It grants no motion by
 * itself — the firmware's own count-target qualification and the Runtime's physical-motion gate still
 * decide whether output happens.
 */
class EspWifiClient(
    context: Context,
    private val scope: CoroutineScope,
    /** WP-C2 attribution sink; the default no-op keeps diagnostics from gating a STOP. */
    private val stopTrace: StopAttributionSink = NoopStopAttributionSink,
) : EspCountGoalControl, CountGoalLink {
    @Suppress("DEPRECATION")
    private val wifiLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
        .createWifiLock(if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MiBotEspControl").apply { setReferenceCounted(false) }
    private val mutable = MutableStateFlow(EspWifiState())
    override val state = mutable.asStateFlow()
    // All state changes go through `mutable.update { it.copy(...) }`. The socket callback,
    // the freshness loop and the STOP/HTTP paths run on different threads; a plain
    // `mutable.value = mutable.value.copy(...)` read-modify-write loses fields written in
    // between (for example a STOP ACK overwritten by a telemetry frame).
    private val robotStore = RobotStateStore()
    private val robotStoreLock = Any()
    private val mutableRobotState = MutableStateFlow(EspRobotState())
    val robotState = mutableRobotState.asStateFlow()
    private var robotPoll: Job? = null
    private enum class RobotApi { UNKNOWN, MAIN_LIVE, LEGACY_HISTORY }
    private var robotApi = RobotApi.UNKNOWN

    suspend fun refreshTrajectory() {
        val gen = generation
        val address = endpoint
        if (!robotReadable(gen, address)) return
        // Trajectory refresh and odometry polling run on independent jobs. The first
        // trajectory tick can arrive before the snapshot job classifies the ESP API,
        // or after the link was recovered. Bootstrap the read-only API once instead
        // of silently publishing an empty list forever.
        if (robotApi == RobotApi.UNKNOWN || synchronized(robotStoreLock) { robotStore.snapshot == null }) {
            refreshSnapshot(gen)
        }
        if (!robotReadable(gen, address) || robotApi == RobotApi.UNKNOWN ||
            synchronized(robotStoreLock) { robotStore.snapshot == null }) return
        if (robotApi == RobotApi.MAIN_LIVE) {
            // Main firmware is the recorder. Resume from last ESP seq, not from local sampling.
            // Four pages per refresh keeps a full 1024-point backlog bounded.
            repeat(4) {
                val cursor = synchronized(robotStoreLock) { robotStore.trajectoryCursor }
                val result = readRobotJson("/api/trajectory?after=$cursor&limit=64", gen, address)
                    .mapRobot { RobotStateParser.parseEspTrajectory(it) }
                if (!robotReadable(gen, address)) return
                val page = result.valueOrNull ?: return // older firmware may not have this endpoint
                val accepted = synchronized(robotStoreLock) {
                    // An old response from a previous boot must not erase live sensor state.
                    if (robotStore.snapshot?.boot != page.boot) false else {
                        robotStore.acceptTrajectory(result, System.currentTimeMillis())
                        publishRobotStateLocked()
                        true
                    }
                }
                if (!accepted) return
                // The only reason to continue after an empty final page is an origin reset:
                // the old cursor was invalidated and the next request must restart at 0.
                val nextCursor = synchronized(robotStoreLock) { robotStore.trajectoryCursor }
                if (!page.hasMore && (page.points.isNotEmpty() || nextCursor == cursor)) return
            }
            return
        }
        val goalId = synchronized(robotStoreLock) { robotStore.snapshot?.task?.id }
        val result = readRobotJson("/api/trajectory" + RobotStateParser.trajectoryQuery(goalId, null), gen, address)
            .mapRobot { RobotStateParser.parseTrajectory(it) }
        if (!robotReadable(gen, address)) return
        synchronized(robotStoreLock) {
            robotStore.acceptTrajectory(result, System.currentTimeMillis())
            publishRobotStateLocked()
        }
    }

    /** One explicit user action; firmware resets odometry origin and its trajectory together. */
    suspend fun resetOdometryOrigin(): String {
        val address = state.value.endpoint
        val token = secret
        if (state.value.connection != "CONNECTED" || address.isBlank() || token.isBlank())
            return "ESP 未连接或控制凭证不可用"
        return try {
            val result = withContext(Dispatchers.IO) {
                val req = Request.Builder().url("$address/api/odom/reset")
                    .header("Authorization", "Bearer $token")
                    .post(ByteArray(0).toRequestBody()).build()
                http.newCall(req).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    if (response.isSuccessful && obj?.optBoolean("ok") == true &&
                        obj.optString("result") == "ODOMETRY_RESET") "已重置 ESP 轨迹原点"
                    else "ESP 拒绝归零：HTTP ${response.code} ${obj?.optString("result").orEmpty()}"
                }
            }
            if (result.startsWith("已重置")) synchronized(robotStoreLock) {
                robotStore.clearTrajectory()
                publishRobotStateLocked()
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            "轨迹原点重置失败：${error.message ?: "网络异常"}"
        }
    }

    suspend fun refreshHistory() {
        if (robotApi != RobotApi.LEGACY_HISTORY) return
        val gen = generation
        val address = endpoint
        if (!robotReadable(gen, address)) return
        val result = readRobotJson("/api/history", gen, address).mapRobot { RobotStateParser.parseHistory(it) }
        if (!robotReadable(gen, address)) return
        synchronized(robotStoreLock) {
            robotStore.acceptHistory(result, System.currentTimeMillis())
            publishRobotStateLocked()
        }
    }

    suspend fun refreshPowerHistory() {
        if (robotApi != RobotApi.LEGACY_HISTORY) return
        val gen = generation
        val address = endpoint
        if (!robotReadable(gen, address)) return
        val result = readRobotJson("/api/power/history", gen, address).mapRobot { RobotStateParser.parsePowerHistory(it) }
        if (!robotReadable(gen, address)) return
        synchronized(robotStoreLock) {
            robotStore.acceptPowerHistory(result, System.currentTimeMillis())
            publishRobotStateLocked()
        }
    }

    private fun robotReadable(gen: Int, address: String): Boolean =
        gen == generation && address == endpoint && mutable.value.connection == "CONNECTED"

    private fun publishRobotStateLocked() {
        mutableRobotState.value = EspRobotState(
            snapshot = robotStore.snapshot,
            trajectory = robotStore.trajectory,
            powerHistory = robotStore.powerHistory,
            tasks = robotStore.tasks,
            trajectoryEstimated = robotStore.trajectoryEstimated,
            trajectoryTruncated = robotStore.trajectoryTruncated,
            trajectoryOriginId = robotStore.trajectoryOriginId,
            stale = robotStore.stale,
            staleReason = robotStore.staleReason,
            lastSuccessAtMs = robotStore.lastSuccessAtMs,
            lastError = robotStore.errorOf(),
        )
    }

    private fun clearRobotState() {
        robotApi = RobotApi.UNKNOWN
        robotPoll?.cancel()
        robotPoll = null
        synchronized(robotStoreLock) {
            robotStore.clear()
            publishRobotStateLocked()
        }
    }

    private fun startRobotStatePolling(gen: Int) {
        if (robotPoll?.isActive == true) return
        robotPoll = scope.launch {
            while (isActive && robotReadable(gen, endpoint)) {
                refreshSnapshot(gen)
                delay(1_000)
            }
        }
    }

    private suspend fun refreshSnapshot(gen: Int) {
        val address = endpoint
        if (!robotReadable(gen, address)) return
        val result: RobotStateResult<dev.mibot.core.link.RobotSnapshot> =
            if (robotApi == RobotApi.LEGACY_HISTORY) {
                readRobotJson("/api/robot", gen, address).mapRobot { RobotStateParser.parseSnapshot(it) }
            } else {
                // The deployed main firmware publishes independent authoritative live sensors.
                // Probe /api/odom once; only legacy firmware uses /api/robot + history endpoints.
                when (val odom = readRobotJson("/api/odom", gen, address)) {
                    is RobotStateResult.Ok -> {
                        robotApi = RobotApi.MAIN_LIVE
                        val power = readRobotJson("/api/power", gen, address).valueOrNull
                        val imu = readRobotJson("/api/imu", gen, address).valueOrNull
                        RobotMainApiParser.parseSnapshot(odom.value, power, imu)
                    }
                    RobotStateResult.UnsupportedFirmware -> {
                        robotApi = RobotApi.LEGACY_HISTORY
                        readRobotJson("/api/robot", gen, address).mapRobot { RobotStateParser.parseSnapshot(it) }
                    }
                    is RobotStateResult.Malformed -> odom
                    is RobotStateResult.MissingBoot -> odom
                    is RobotStateResult.HttpError -> odom
                    is RobotStateResult.Transport -> odom
                }
            }
        if (!robotReadable(gen, address)) return
        // Live telemetry landed: this is what proves the Wi-Fi link is carrying fresh data, and it
        // must be visible to the STOP proof even though /api/status was never polled here.
        if (result is RobotStateResult.Ok) {
            mutable.update { it.copy(lastRobotAtMs = SystemClock.elapsedRealtime()) }
        }
        synchronized(robotStoreLock) {
            robotStore.acceptSnapshot(result, System.currentTimeMillis())
            publishRobotStateLocked()
        }
    }

    private suspend fun readRobotJson(path: String, gen: Int, address: String): RobotStateResult<String> {
        if (!robotReadable(gen, address)) return RobotStateResult.Transport("连接已变更")
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(address + path).header("Cache-Control", "no-store").build()
                http.newCall(request).execute().use { response ->
                    if (!robotReadable(gen, address)) return@use RobotStateResult.Transport("连接已变更")
                    val source = response.body?.source()
                    source?.request(MAX_ROBOT_STATE_BYTES + 1L)
                    val bytes = source?.buffer?.snapshot()?.toByteArray() ?: ByteArray(0)
                    val body = bytes.toString(Charsets.UTF_8)
                    if (bytes.size > MAX_ROBOT_STATE_BYTES) {
                        RobotStateResult.Malformed("响应超过 ${MAX_ROBOT_STATE_BYTES / 1024} KiB")
                    } else if (!response.isSuccessful) {
                        RobotStateParser.httpFailure(response.code, body)
                    } else if (!robotReadable(gen, address)) {
                        RobotStateResult.Transport("连接已变更")
                    } else {
                        RobotStateResult.Ok(body)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                RobotStateResult.Transport(e.message ?: e::class.java.simpleName)
            }
        }
    }

    private inline fun <T> RobotStateResult<String>.mapRobot(parse: (String) -> RobotStateResult<T>): RobotStateResult<T> =
        when (this) {
            is RobotStateResult.Ok -> parse(value)
            RobotStateResult.UnsupportedFirmware -> RobotStateResult.UnsupportedFirmware
            is RobotStateResult.Malformed -> this
            is RobotStateResult.MissingBoot -> this
            is RobotStateResult.HttpError -> this
            is RobotStateResult.Transport -> this
        }

    /**
     * Latest runtime count-gate + stored calibration snapshot, straight from the firmware.
     *
     * `null` means "never read", never "qualified": only the board decides qualification, and a host
     * that has not asked must not guess.
     */
    val gate = MutableStateFlow<dev.mibot.core.link.EspGateStatus?>(null)

    /** Operator-facing result of the last calibration/gate command; blank before the first one. */
    val calibrationFeedback = MutableStateFlow("")
    private var gateSequence = 0L
    private var calibrationSequence = 0L
    private val calibrationMutex = Mutex()
    private data class PendingCalibrationAck(
        val session: Long,
        val epoch: Long,
        val sequence: Long,
        val deferred: CompletableDeferred<EspCalibrationOutcome>,
    )
    @Volatile private var pendingCalibrationAck: PendingCalibrationAck? = null

    @Volatile internal var controlFeedbackForDiagnostics: Pair<String, Long>? = null
        private set

    /**
     * Receives every control-socket message that carries an `ack`, exactly as received.
     *
     * Set by [EspCountGoalWiring] while a count-goal frame transport is attached. The sink runs on the
     * socket callback coroutine and must only hand the bytes to the transport's correlator.
     */
    @Volatile override var countGoalReplySink: ((ByteArray, Long, Long) -> Unit)? = null
    private val preferences = context.getSharedPreferences("esp-local", Context.MODE_PRIVATE)
    private val tokenStore = EspTokenStore(context.applicationContext)
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var routeNetwork: Network? = null
    @Volatile private var localHotspotSubnet: EspHotspotSubnet? = null
    /** Gateway IPv4 of [routeNetwork], for a BLE-verified probe when the saved ESP IP is stale. */
    @Volatile private var routeGatewayIp: String? = null
    /** True only when [http] really carries the Network's socket factory (not a VPN default route). */
    @Volatile private var routeHttpBound = false
    @Volatile private var routeRefresh: (() -> Unit)? = null
    private fun hasEspRoute() = routeNetwork != null || localHotspotSubnet != null

    /** Called when a restore attempt has no Wi-Fi route and only the network controller can find one. */
    fun setRouteRefreshCallback(callback: () -> Unit) { routeRefresh = callback }
    private fun endpointRoutedLocally(address: String): Boolean {
        if (routeNetwork != null) return true
        // The stored endpoint is host:port without a scheme; java.net.URI would reject it.
        val host = runCatching {
            if ("://" in address) URI(address).host else address.substringBefore(':').substringAfter('/')
        }.getOrNull() ?: return false
        // Original design: the phone runs its own hotspot (`localHotspotSubnet`). 2026-05-12 field
        // case: phone and ESP simply share an ordinary router, so there is no hotspot subnet and
        // this rejected every endpoint — Wi-Fi never came up even though BLE had already verified
        // the boot. A host inside the active Wi-Fi link's own prefix is reachable by definition;
        // that is a topology fact, not a trust decision (BLE still proves the boot).
        val routed = localHotspotSubnet?.contains(host) == true || sharesActiveWifiPrefix(host)
        if (!routed) android.util.Log.i("MiBotEspCommand",
            "AP_ROUTE_MISS host=$host subnet=${localHotspotSubnet?.gateway ?: "none"}")
        return routed
    }

    /** True when [host] sits inside the IPv4 prefix of the currently associated Wi-Fi link. */
    private fun sharesActiveWifiPrefix(host: String): Boolean {
        val network = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val links = connectivity.getLinkProperties(network) ?: return false
        val target = runCatching { InetAddress.getByName(host) }.getOrNull()
        val targetV4 = target?.address
        if (targetV4 == null || targetV4.size != 4) return false
        return links.linkAddresses.any { la ->
            val localV4 = la.address.address
            localV4.size == 4 && la.prefixLength in 8..31 &&
                prefixMatches(localV4, targetV4, la.prefixLength)
        }
    }

    private fun prefixMatches(a: ByteArray, b: ByteArray, prefixBits: Int): Boolean {
        val whole = prefixBits / 8
        for (i in 0 until whole) if (a[i] != b[i]) return false
        val rem = prefixBits % 8
        if (rem > 0) {
            val mask = (0xFF shl (8 - rem)) and 0xFF
            if ((a[whole].toInt() and mask) != (b[whole].toInt() and mask)) return false
        }
        return true
    }
    @Volatile private var http = buildHttpClient(null)

    private fun vpnActiveNow(): Boolean =
        connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true

    private fun buildHttpClient(network: Network?): OkHttpClient = OkHttpClient.Builder()
        .callTimeout(8, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS).pingInterval(10, TimeUnit.SECONDS)
        // ESP32 httpd has only 8 open sockets total (shared with /ws control + /ws/telemetry + NavHttpClient).
        // Default OkHttp pool (5 idle sockets x 5 min) saturates httpd and triggers lru_purge_enable to evict
        // the long-lived control WebSocket (remoteFd), causing BodyDisconnected -> STOP mid-exploration!
        .connectionPool(okhttp3.ConnectionPool(1, 5, TimeUnit.SECONDS))
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 2
            maxRequestsPerHost = 2
        })
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .apply {
            // A lockdown VPN can reject binding to the underlying Wi-Fi with EPERM.
            // Respect its default route; endpoints remain confined to the local ESP policy.
            val vpnActive = vpnActiveNow()
            network?.takeUnless { vpnActive }?.let { route ->
            socketFactory(route.socketFactory)
            dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = route.getAllByName(hostname).toList()
            })
        } }.build()

    /** Bind only ESP HTTP/WebSocket traffic to its matching Wi-Fi Network. */
    fun setLocalNetwork(network: Network?, hotspotSubnet: EspHotspotSubnet? = null, gatewayIp: String? = null) {
        // An AP/tethering interface has a local IPv4 route but no ConnectivityManager Wi-Fi Network.
        // Unbound sockets use the kernel's directly connected AP subnet (including with mobile data).
        if (routeNetwork == network && localHotspotSubnet == hotspotSubnet && routeGatewayIp == gatewayIp) return
        // Logged unconditionally on purpose: with desired=false this line used to stay silent, so a
        // route flap that tore the control socket down looked like an unexplained Wi-Fi drop.
        android.util.Log.w("MiBotEspCommand",
            "ESP_ROUTE_CHANGED wasNetwork=${routeNetwork != null} nowNetwork=${network != null} " +
                "wasHotspot=${localHotspotSubnet?.gateway ?: "none"} nowHotspot=${hotspotSubnet?.gateway ?: "none"} " +
                "gateway=${gatewayIp ?: "none"} desired=$desired state=${mutable.value.connection} boot=${mutable.value.boot}")
        routeNetwork = network
        routeGatewayIp = if (network != null) gatewayIp else null
        routeGatewayGeneration++
        localHotspotSubnet = if (network == null) hotspotSubnet else null
        apScan?.cancel(); apScan = null
        gatewayProbe?.cancel(); gatewayProbe = null
        nextApScanAtMs = 0L
        nextGatewayProbeAtMs = 0L
        val previous = http
        val reconnect = desired
        val targetEndpoint = endpoint
        val targetSecret = secret
        if (reconnect) {
            disconnect(preservePreference = true)
            desired = true
            endpoint = targetEndpoint
            secret = targetSecret
        }
        http = buildHttpClient(network)
        routeHttpBound = network != null && !vpnActiveNow()
        previous.dispatcher.cancelAll()
        previous.connectionPool.evictAll()
        previous.dispatcher.executorService.shutdown()
        if (reconnect) {
            if (hasEspRoute()) connectBound(targetEndpoint, targetSecret)
            else mutable.update { it.copy(connection = EspWifiRouteGate.WAITING_ROUTE, endpoint = targetEndpoint,
                error = if (localHotspotSubnet != null && routeNetwork == null)
                    "ESP_OLD_IP_OUTSIDE_HOTSPOT_SCANNING" else "ESP_WIFI_ROUTE_UNAVAILABLE",
                receivedAt = 0, session = 0, motionPermit = false, armed = false) }
        }
    }
    private var discovery: NsdManager.DiscoveryListener? = null
    private var apScan: Job? = null
    private var nextApScanAtMs = 0L
    private var gatewayProbe: Job? = null
    private var nextGatewayProbeAtMs = 0L
    private var routeGatewayGeneration = 0
    private var control: WebSocket? = null
    private var telemetry: WebSocket? = null
    private var connectionJob: Job? = null
    private var heartbeat: Job? = null
    private var freshness: Job? = null
    private var reconnect: Job? = null
    private var generation = 0
    /** Session generations for queued work and an owed STOP; see [LinkSessionFence]. */
    private val stopFence = LinkSessionFence()
    /** What the owed STOP must be: an ordinary STOP or the latching ESTOP the operator asked for. */
    private var stopOwedCommand = "STOP"
    /** Caller of the STOP this session owes; a reconnect replay keeps the original attribution. */
    private var stopOwedCallerTag: StopCallerTag? = null
    private var desired = false
    private var endpoint = ""
    private var secret = ""
    private var session = 0L
    private var epoch = 1L
    private var seq = 0L
    private var stopSequence = 0L
    private var estopSequence = 0L
    /**
     * The single CLEARSTOP transaction. It is cancelled by a new STOP/ESTOP (guard generation),
     * never retried in the background, and holds one ACK waiter per step.
     */
    private var clearStopGuardStopGen = 0L
    private var clearStopTxJob: Job? = null
    private var clearStopTxActive = false
    private var clearStopInitialLatchSeq: Long? = null
    private data class ClearStepAck(
        val session: Long, val epoch: Long, val sequence: Long,
        val deferred: CompletableDeferred<EspBleProtocol.CommandReply?>,
    )
    private var clearStepAck: ClearStepAck? = null
    private var sessionRenewWaiter: CompletableDeferred<Long?>? = null
    private var lastHeartbeatAckAtMs = 0L
    /** Monotonic ESTOP count per client; ESTOP_TX lines carry the caller and the reason. */
    private val estopTxCount = AtomicLong()
    private var motion: Job? = null
    /** The target the running renewal loop is holding, so a repeated hold() is a no-op. */
    private var holdTarget: Pair<Int, Int>? = null
    /**
     * When the ESP last acknowledged motion for the current press. This is transport evidence, not a
     * state field: it must not churn the state flow at the renewal rate.
     */
    var lastMotionAckAtMs: Long = 0L
        private set
    private var permit = false
    private var pendingMotion = 0L
    private val motionPending = linkedMapOf<Long, PendingRead>()
    private var pendingMotionCommand = "DRIVE"
    private var armSequence = 0L
    private var takeoverSequence = 0L
    private var takeoverPendingAt = 0L
    private var armPendingAt = 0L
    private var sessionRefreshPending = false
    private var speedSequence = 0L
    private var wheelMaskSequence = 0L
    /** The mask the last WHEELMASK frame asked for, so a STATUS frame can confirm it if the ACK is lost. */
    private var pendingWheelMask: Int? = null
    private var clockOffset = Long.MIN_VALUE
    private var httpClock: Pair<Long, Long>? = null
    private data class PendingRead(val sequence: Long, val epoch: Long, val at: Long)
    private var pendingStatus: PendingRead? = null
    private var pendingStop: PendingRead? = null
    private val finiteGoalLock = Any()
    private var finiteGoalInFlight = false
    private var stopDuringFiniteGoal = false
    val finiteGoalUnsupported = MutableStateFlow(false)
    private var lastControlAckSequence = 0L
    private var sessionCall: Call? = null
    private var recoveryAttempt = 0
    private var discoveryGeneration = 0
    private val discoveredServices = mutableMapOf<String, String>()
    /** Authenticated BLE boot is independent proof before reusing an ESP control token at a new IP. */
    private var trustedBleBoot: (() -> Long?)? = null
    private var nsdRecoveryInFlight: String? = null
    fun setTrustedBleBoot(source: () -> Long?) { trustedBleBoot = source }

    private suspend fun recoverDiscoveredAddress(address: String, generation: Int) {
        if (generation != discoveryGeneration || !hasEspRoute() || !restoreAuthorized()) return
        if (mutable.value.connection !in setOf("CONNECTING", "RECONNECTING", "ERROR")) return
        val newEndpoint = EspLocalEndpoint.parse(address, "discovery-validation") ?: return
        if (newEndpoint == endpoint || nsdRecoveryInFlight != null) return
        val knownBoot = trustedBleBoot?.invoke()?.takeIf { it > 0L } ?: return
        nsdRecoveryInFlight = address
        try {
            // Read-only probe with no token. A discovered service alone does not prove identity.
            val currentClient = http
            val detectedBoot = withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder().url("$newEndpoint/api/status")
                        .header("Cache-Control", "no-store").build()
                    val call = currentClient.newCall(request)
                    call.timeout().timeout(2, TimeUnit.SECONDS)
                    call.execute().use { response ->
                        if (!response.isSuccessful || response.body == null ||
                            response.body!!.contentLength() > 8192L) return@use null
                        val body = response.body!!.string()
                        if (body.length !in 1..8192) return@use null
                        JSONObject(body).takeIf { it.optString("protocol") == "ESP-COMM/1.1" }
                            ?.optLong("boot")?.takeIf { it > 0 }
                    }
                }.getOrNull()
            }
            // Recheck all the fences after the network request: BLE may have reconnected or
            // the operator may have manually changed the target while we were probing.
            if (detectedBoot == knownBoot && trustedBleBoot?.invoke() == knownBoot &&
                generation == discoveryGeneration && hasEspRoute() && restoreAuthorized() &&
                mutable.value.connection in setOf("CONNECTING", "RECONNECTING", "ERROR") &&
                newEndpoint != endpoint) {
                android.util.Log.i("MiBotEspCommand", "BLE_VERIFIED_NSD_RECOVERY address=$address")
                connect(address, savedToken()) // persists only after the authenticated ESP handshake
            }
        } finally {
            if (nsdRecoveryInFlight == address) nsdRecoveryInFlight = null
        }
    }
    fun autoReconnectEnabled() = preferences.getBoolean("autoReconnect", true)
    fun setAutoReconnect(enabled: Boolean) {
        preferences.edit().putBoolean("autoReconnect", enabled).apply()
        if (!enabled && mutable.value.connection == "RECONNECTING") disconnect(true)
    }
    fun forgetConnection() {
        disconnect(); secret = ""
        runCatching { tokenStore.forget() }
        preferences.edit().remove("token").remove("endpoint").remove(KEY_AUTH_REJECTED).putBoolean("autoConnect", false).apply()
    }
    /**
     * True when this link may be restored without the operator doing anything: automatic reconnect is
     * enabled, the connection was authorised and a token is stored. Deliberately independent of the
     * other transport's state (D041).
     */
    private fun isLiteralEndpoint(value: String): Boolean {
        val name = runCatching { URI(if (value.startsWith("http://")) value else "http://$value").host }.getOrNull() ?: return false
        return name.contains(':') || name.matches(Regex("[0-9]+(\\.[0-9]+){3}"))
    }
    fun restoreAuthorized() = autoReconnectEnabled() && preferences.getBoolean("autoConnect", false) &&
        !preferences.getBoolean(KEY_AUTH_REJECTED, false) &&
        savedToken().isNotBlank() && isLiteralEndpoint(savedEndpoint())
    fun savedEndpoint() = preferences.getString("endpoint", "mibot9.local") ?: "mibot9.local"
    fun savedToken(): String = runCatching { tokenStore.read().orEmpty() }.getOrDefault("")
    fun savedFiniteGoalId() = preferences.getInt("finiteGoalId", 0)
    fun rememberFiniteGoalId(id: Int) { if (id > 0) preferences.edit().putInt("finiteGoalId", id).apply() }

    /** Read the ESP's own current/last finite goal. Never retries or sends motion. */
    suspend fun readFiniteGoal(): JSONObject? {
        val address = state.value.endpoint
        finiteGoalUnsupported.value = false
        if (address.isBlank() || state.value.connection != "CONNECTED") return null
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url("$address/api/goal").header("Cache-Control", "no-store").build())
                    .execute().use { response ->
                        if (response.code == 404) { finiteGoalUnsupported.value = true; return@use null }
                        val body = response.body
                        if (!response.isSuccessful || body == null || body.contentLength() > 8192) null
                        else body.string().takeIf { it.length in 1..8192 }?.let { JSONObject(it) }
                            ?.takeIf { it.optBoolean("ok", false) && it.opt("active") is Boolean }
                    }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }

    /** Direct read through the existing HTTP parser; no cached RobotStateStore sample. */
    suspend fun readInstantOdometry(): JSONObject? = readFreshNavigationJson("/api/odom")

    suspend fun readInstantImu(): JSONObject? = readFreshNavigationJson("/api/imu")

    private suspend fun readFreshNavigationJson(path: String): JSONObject? {
        val gen = generation
        val address = endpoint
        if (!robotReadable(gen, address)) return null
        val body = readRobotJson(path, gen, address).valueOrNull ?: return null
        if (!robotReadable(gen, address)) return null
        return runCatching { JSONObject(body) }.getOrNull()?.takeIf { it.optBoolean("ok") }
    }

    suspend fun readImu(): JSONObject? {
        val address = state.value.endpoint
        if (address.isBlank() || state.value.connection != "CONNECTED") return null
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url("$address/api/imu").header("Cache-Control", "no-store").build())
                    .execute().use { response ->
                        val body = response.body
                        if (!response.isSuccessful || body == null || body.contentLength() > 8192) null
                        else body.string().takeIf { it.length in 1..8192 }?.let { JSONObject(it) }
                            ?.takeIf { it.optBoolean("ok", false) }
                    }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }

    /**
     * Read fresh, physical ESP /api/odom for visual navigation. Never resets
     * origin or authorizes motion; stale/invalid geometry stays null.
     */
    suspend fun readNavigationOdometry(): JSONObject? {
        val current = state.value
        if (current.connection != "CONNECTED" || current.endpoint.isBlank() || current.boot <= 0)
            return null
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url("${current.endpoint}/api/odom")
                    .header("Cache-Control", "no-store").build()).execute().use { response ->
                    val body = response.body ?: return@use null
                    if (!response.isSuccessful || body.contentLength() > 2048) return@use null
                    val json = JSONObject(body.string())
                    val x = json.optDouble("xMm", Double.NaN)
                    val y = json.optDouble("yMm", Double.NaN)
                    val heading = json.optDouble("headingDeg", Double.NaN)
                    if (json.optBoolean("ok") && json.optString("result") == "ODOMETRY" &&
                        json.optBoolean("valid") && json.optString("frame") == "LOCAL_RESET" &&
                        !json.optBoolean("absolute", true) &&
                        json.optLong("boot") == current.boot &&
                        json.optLong("originId") > 0 &&
                        json.optLong("ageMs", -1) in 0..250 &&
                        x.isFinite() && y.isFinite() && heading.isFinite())
                        json else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Newer firmware supports lookup by ID; older firmware ignores the query and lacks `found`. */
    suspend fun readFiniteGoalById(id: Int): JSONObject? {
        val address = state.value.endpoint
        if (id <= 0 || address.isBlank() || state.value.connection != "CONNECTED") return null
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url("$address/api/goal?id=$id").header("Cache-Control", "no-store").build())
                    .execute().use { response ->
                        val body = response.body
                        if (!response.isSuccessful || body == null || body.contentLength() > 8192) null
                        else body.string().takeIf { it.length in 1..8192 }?.let { JSONObject(it) }
                            ?.takeIf { it.optBoolean("ok", false) && it.opt("found") is Boolean }
                    }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }

    /** Legacy text for existing UI/vision callers; navigation uses the typed method instead. */
    suspend fun sendFiniteGoal(command: String): String {
        val result = submitFiniteGoal(command)
        return when (result.state) {
            EspTaskSubmissionState.ACCEPTED -> "已接收：${result.reason}；等待实际结果"
            EspTaskSubmissionState.REJECTED -> "ESP 拒绝：${result.reason}"
            EspTaskSubmissionState.UNKNOWN -> "发送结果未知：${result.reason}；不会自动重发"
        }
    }

    /** Send once through the existing fenced HTTP path; no ambiguity is hidden in Chinese text. */
    suspend fun submitFiniteGoal(command: String, expectedBoot: Long? = null): EspTaskSubmission {
        val id = EspTaskSubmission.parseId(command)
        val initialBoot = mutable.value.boot.takeIf { it > 0 }
        fun result(state: EspTaskSubmissionState, reason: String, boot: Long? = initialBoot) =
            EspTaskSubmission(state, id, boot, "WIFI", reason)
        if (id == null || command.length !in 1..384 || command.any { it.code !in 32..126 })
            return result(EspTaskSubmissionState.REJECTED, "INVALID_COMMAND")
        val address = state.value.endpoint
        val token = secret
        if (initialBoot == null || state.value.connection != "CONNECTED" || address.isBlank() || token.isBlank())
            return result(EspTaskSubmissionState.UNKNOWN, "WIFI_UNAVAILABLE")
        if (expectedBoot != null && initialBoot != expectedBoot)
            return result(EspTaskSubmissionState.UNKNOWN, "BOOT_CHANGED")
        if (state.value.stopAck !in listOf("NOT_SENT", "ESP_ACK_STOP", "HTTP_ACK_STOP") &&
            !(state.value.stopAck == "ESP_ACK_ESTOP" && state.value.estopLatched == false))
            return result(EspTaskSubmissionState.REJECTED, "STOP_UNCONFIRMED")
        if (permit || motion?.isActive == true || pendingMotion != 0L || armSequence != 0L)
            return result(EspTaskSubmissionState.REJECTED, "MANUAL_CONTROL_ACTIVE")
        synchronized(finiteGoalLock) {
            if (finiteGoalInFlight) return result(EspTaskSubmissionState.REJECTED, "TASK_BUSY")
            finiteGoalInFlight = true
        }
        return try {
            // Do not replay a possibly-executed command when TASKQUERY cannot prove its absence.
            val prior = readFiniteGoalById(id)
                ?: return result(EspTaskSubmissionState.UNKNOWN, "TASK_QUERY_UNAVAILABLE")
            if (prior.optLong("boot", -1L) != initialBoot || prior.optInt("id", -1) != id ||
                !prior.has("found"))
                return result(EspTaskSubmissionState.UNKNOWN, "TASK_QUERY_IDENTITY")
            if (prior.optBoolean("found"))
                return result(EspTaskSubmissionState.ACCEPTED, "ALREADY_PRESENT")
            withContext(Dispatchers.IO) {
                try {
                    val fence = http.newCall(Request.Builder().url("$address/api/status")
                        .header("Cache-Control", "no-store").build())
                        .execute().use { response ->
                            val body = response.body
                            if (!response.isSuccessful || body == null || body.contentLength() > 8192) null
                            else body.string().takeIf { it.length in 1..8192 }?.let { JSONObject(it) }
                                ?.let { status ->
                                    val boot = status.optLong("boot")
                                    if (status.optString("protocol") != "ESP-COMM/1.1" ||
                                        boot != initialBoot || !status.has("stopCounter")) null
                                    else status.getLong("stopCounter")
                                        .takeIf { it in 0..0xffffffffL }?.let { boot to it }
                                }
                        } ?: return@withContext result(EspTaskSubmissionState.UNKNOWN, "STOP_FENCE_UNAVAILABLE")
                    if (synchronized(finiteGoalLock) { stopDuringFiniteGoal })
                        return@withContext result(EspTaskSubmissionState.REJECTED, "STOP_PENDING")
                    val request = Request.Builder().url("$address/api/motion")
                        .header("Authorization", "Bearer $token")
                        .header("X-Stop-Counter", fence.second.toString())
                        .header("X-ESP-Boot", fence.first.toString())
                        .post(command.toRequestBody("text/plain".toMediaType())).build()
                    http.newCall(request).execute().use { response ->
                        val payload = response.body?.string().orEmpty()
                        val reply = runCatching { JSONObject(payload) }.getOrNull()
                        when {
                            response.isSuccessful && reply?.optBoolean("ok") == true ->
                                result(EspTaskSubmissionState.ACCEPTED, reply.optString("result", "OK"))
                            response.isSuccessful && reply?.has("ok") == true ->
                                result(EspTaskSubmissionState.REJECTED, reply.optString("result", "REJECTED"))
                            response.code in 400..499 ->
                                result(EspTaskSubmissionState.REJECTED, "HTTP_${response.code}")
                            else -> result(EspTaskSubmissionState.UNKNOWN, "HTTP_${response.code}_OR_REPLY_UNKNOWN")
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { result(EspTaskSubmissionState.UNKNOWN, "TRANSPORT_UNCONFIRMED") }
            }
        } finally {
            val repeatStop = synchronized(finiteGoalLock) {
                finiteGoalInFlight = false
                stopDuringFiniteGoal.also { stopDuringFiniteGoal = false }
            }
            if (repeatStop) requestHttpStop(owedStopTag(), stopOwedCommand)
        }
    }

    fun discover() {
        discoverHotspotCandidates()
        if (discovery != null) return
        val gen = ++discoveryGeneration
        mutable.update { it.copy(discoveryRunning = true, discoveryError = "") }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) { scope.launch { if (gen == discoveryGeneration) mutable.update { it.copy(discoveryRunning = false) } } }
            override fun onServiceLost(info: NsdServiceInfo) { scope.launch {
                if (gen == discoveryGeneration) { discoveredServices.remove(info.serviceName)
                    mutable.update { it.copy(discovered = discoveredServices.values.distinct().take(8)) } }
            } }
            override fun onStartDiscoveryFailed(type: String, code: Int) { scope.launch {
                if (gen == discoveryGeneration) { discovery = null; mutable.update { it.copy(discoveryRunning = false, discoveryError = "DISCOVERY_FAILED_$code") } }
            } }
            override fun onStopDiscoveryFailed(type: String, code: Int) { scope.launch {
                if (gen == discoveryGeneration) { discovery = null; mutable.update { it.copy(discoveryRunning = false, discoveryError = "DISCOVERY_STOP_FAILED_$code") } }
            } }
            @Suppress("DEPRECATION")
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceName.startsWith("mibot", true)) return
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(service: NsdServiceInfo, code: Int) = Unit
                    override fun onServiceResolved(service: NsdServiceInfo) {
                        val host = service.host?.hostAddress ?: return
                        val address = if (host.contains(':')) "[$host]:${service.port}" else "$host:${service.port}"
                        scope.launch {
                            if (gen != discoveryGeneration || EspLocalEndpoint.parse(address, "discovery-validation") == null) return@launch
                            if (discoveredServices.size < 8 || service.serviceName in discoveredServices) discoveredServices[service.serviceName] = address
                            mutable.update { it.copy(discovered = discoveredServices.values.distinct().take(8)) }
                            if (service.port == 80 && service.host is Inet4Address) {
                                recoverDiscoveredAddress(address, gen)
                            }
                        }
                    }
                })
            }
        }
        discovery = listener
        runCatching { nsd.discoverServices("_mibot._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { discovery = null; mutable.update { it.copy(discoveryRunning = false, discoveryError = "DISCOVERY_FAILED") } }
    }

    fun stopDiscovery() {
        apScan?.cancel(); apScan = null
        gatewayProbe?.cancel(); gatewayProbe = null
        discoveryGeneration++; discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }; discovery = null
        mutable.update { it.copy(discoveryRunning = false) }
    }

    fun connect(host: String, token: String) {
        // An operator-initiated retry is the recovery path after a rejected saved credential.
        preferences.edit().remove(KEY_AUTH_REJECTED).apply()
        val localEndpoint = EspLocalEndpoint.parse(host, token)
        if (localEndpoint == null) {
            disconnect(preservePreference = true); mutable.update { it.copy(error = "INVALID_HOST_OR_TOKEN") }; return
        }
        // A new login attempt must not erase the saved startup preference before it succeeds.
        // An explicit user disconnect still clears it through disconnect(false).
        disconnect(preservePreference = true)
        if (routeNetwork == null) {
            connectBound(localEndpoint, token)
            return
        }
        if (!isLiteralEndpoint(localEndpoint)) {
            mutable.update { it.copy(connection = "CONNECTING", error = "") }
            val gen = generation
            val network = routeNetwork ?: run {
                connectBound(localEndpoint, token)
                return
            }
            connectionJob = scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    runCatching {
                        val uri = URI(localEndpoint)
                        network.getAllByName(uri.host).filterIsInstance<Inet4Address>()
                            .mapNotNull { address -> address.hostAddress?.let { host -> host + if (uri.port > 0) ":${uri.port}" else "" } }
                            .firstNotNullOfOrNull { address -> EspLocalEndpoint.parse(address, token) }
                    }.getOrNull()
                }
                if (gen != generation) return@launch
                if (resolved == null) mutable.update { it.copy(connection = "ERROR", error = "ADDRESS_RESOLUTION_FAILED") }
                else connectBound(resolved, token)
            }
            return
        }
        connectBound(localEndpoint, token)
    }

    private fun connectBound(localEndpoint: String, token: String) {
        endpoint = localEndpoint; secret = token; desired = true; recoveryAttempt = 0
        if (!endpointRoutedLocally(localEndpoint)) {
            if (wifiLock.isHeld) wifiLock.release()
            mutable.update { it.copy(connection = EspWifiRouteGate.WAITING_ROUTE, endpoint = localEndpoint,
                error = if (localHotspotSubnet != null && routeNetwork == null)
                    "ESP_OLD_IP_OUTSIDE_HOTSPOT_SCANNING" else "ESP_WIFI_ROUTE_UNAVAILABLE",
                receivedAt = 0, session = 0, motionPermit = false, armed = false) }
            return
        }
        // A tethered AP is already maintained by the OS, so a failure to lock is fatal only there.
        // A direct LAN link gets the lock best-effort: the low-latency mode keeps the radio awake
        // between our 350 ms control frames instead of parking it in power save.
        val locked = runCatching { if (!wifiLock.isHeld) wifiLock.acquire() }.isSuccess
        if (routeNetwork != null && !locked) {
            mutable.update { it.copy(connection = "ERROR", error = "WIFI_LOCK_UNAVAILABLE") }
            return
        }
        open()
    }

    private fun open() {
        if (!desired || !endpointRoutedLocally(endpoint)) {
            if (wifiLock.isHeld) wifiLock.release()
            mutable.update { it.copy(connection = EspWifiRouteGate.WAITING_ROUTE, endpoint = endpoint,
                error = if (localHotspotSubnet != null && routeNetwork == null)
                    "ESP_OLD_IP_OUTSIDE_HOTSPOT_SCANNING" else "ESP_WIFI_ROUTE_UNAVAILABLE",
                receivedAt = 0, session = 0, motionPermit = false, armed = false) }
            return
        }
        val gen = ++generation
        // A reconnect is a new session generation. An owed STOP survives it; every STOP receipt
        // captured in the previous session does not.
        val sessionGen = stopFence.open()
        clearRobotState()
        mutable.update { it.copy(connection = "CONNECTING", endpoint = endpoint, error = "", socketFailure = "",
            receivedAt = 0, session = 0, stopAck = if (stopFence.owesStop()) "SENT_NOT_ACKNOWLEDGED" else "NOT_SENT",
            linkGeneration = sessionGen, stopGeneration = 0, stopAckGeneration = 0,
            stopOwed = stopFence.owesStop(),
            armed = false, enabled = false, motionPermit = false, owner = "UNKNOWN", pwm = emptyList(), counts = emptyList(),
            statusResult = "NOT_REQUESTED", roundTripMs = null, controlAckAtMs = 0, nextRetryAtMs = 0, linkHold = false) }
        sessionRefreshPending = false
        session = 0; epoch = 1; seq = 0; stopSequence = 0; wheelMaskSequence = 0; pendingWheelMask = null; estopSequence = 0; clearStopTxActive = false; clearStopTxJob?.cancel(); clearStopTxJob = null; clearStepAck = null; sessionRenewWaiter = null; clearStopInitialLatchSeq = null; armSequence = 0; pendingMotion = 0; motionPending.clear(); permit = false; clockOffset = Long.MIN_VALUE; httpClock = null; controlFeedbackForDiagnostics = null
        pendingStatus = null; pendingStop = null; lastControlAckSequence = 0
        freshness?.cancel()
        val openedAt = SystemClock.elapsedRealtime()
        freshness = scope.launch {
            while (isActive && gen == generation) {
                delay(250)
                val current = mutable.value
                val now = SystemClock.elapsedRealtime()
                if (pendingStop?.let { now - it.at > EspLinkPolicy.DIAGNOSTIC_ACK_MS } == true) {
                    mutable.update { it.copy(stopAck = "TIMEOUT_UNKNOWN") }
                    failed(gen, "STOP_ACK_TIMEOUT"); return@launch
                }
                // A dropped STATUS reply is only a lost read, not proof the link is gone: the heartbeat
                // ACK age below is what decides that, and it may now ride a multi-second radio gap.
                if (pendingStatus?.let { now - it.at > EspLinkPolicy.DIAGNOSTIC_ACK_MS } == true) {
                    pendingStatus = null
                    mutable.update { it.copy(statusResult = "TIMEOUT_UNKNOWN") }
                }
                EspLinkPolicy.lost(current.connection == "CONNECTED", openedAt, current.receivedAt,
                    current.controlAckAtMs, SystemClock.elapsedRealtime())?.let {
                    failed(gen, it); return@launch
                }
                val holding = EspLinkPolicy.holding(current.connection == "CONNECTED", current.receivedAt,
                    current.controlAckAtMs, SystemClock.elapsedRealtime())
                if (holding != current.linkHold) {
                    if (holding) android.util.Log.w("MiBotEspCommand",
                        "ESP_LINK_HOLD telemetryAgeMs=${now - current.receivedAt} " +
                            "controlAckAgeMs=${now - current.controlAckAtMs}")
                    mutable.update { it.copy(linkHold = holding) }
                }
            }
        }
        connectionJob = scope.launch {
            try {
                val clock = withContext(Dispatchers.IO) {
                    try {
                        val call = http.newCall(Request.Builder().url("$endpoint/api/status").header("Cache-Control", "no-store").build())
                        call.timeout().timeout(1500, TimeUnit.MILLISECONDS); sessionCall = call
                        val began = SystemClock.elapsedRealtime()
                        call.execute().use { response ->
                            val body = response.body
                            if (!response.isSuccessful || body == null || body.contentLength() > 8192) return@use null
                            val text = body.string().takeIf { it.length in 1..8192 } ?: return@use null
                            val data = JSONObject(text)
                            val received = SystemClock.elapsedRealtime()
                            val boot = data.getLong("boot"); val at = data.getLong("at")
                            if (data.optString("protocol") != "ESP-COMM/1.1" || boot !in 1..0xffffffffL || at !in 0..0xffffffffL) return@use null
                            android.util.Log.i("MiBotEspCommand", "CLOCK_HTTP boot=$boot rttMs=${received-began}")
                            boot to (at - received)
                        }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                }
                if (gen != generation) return@launch
                httpClock = requireNotNull(clock) { "INVALID_DEVICE_STATUS" }
                val ticket = withContext(Dispatchers.IO) {
                    val call = http.newCall(Request.Builder().url("$endpoint/session").header("Authorization", "Bearer $secret").build())
                    sessionCall = call
                    call.execute().use { response ->
                            require(response.isSuccessful) { "SESSION_HTTP_${response.code}" }
                            val body = requireNotNull(response.body) { "INVALID_TICKET" }
                            body.byteStream().use(EspSessionTicket::read)
                        }
                }
                require(ticket.matches(Regex("[0-9a-fA-F]{32}"))) { "INVALID_TICKET" }
                if (gen != generation) return@launch
                val tokenSaved = runCatching { tokenStore.save(secret); true }.getOrDefault(false)
                preferences.edit()
                    .putString("endpoint", endpoint.removePrefix("http://"))
                    .remove("token")
                    .putBoolean("autoConnect", tokenSaved)
                    .remove(KEY_AUTH_REJECTED)
                    .apply()
                val wsBase = endpoint.replaceFirst("http://", "ws://")
                control = http.newWebSocket(Request.Builder().url("$wsBase/ws").build(), listener(gen, false, ticket))
                telemetry = http.newWebSocket(Request.Builder().url("$wsBase/telemetry").build(), listener(gen, true, ""))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val reason = e.message?.takeIf { it.matches(Regex("SESSION_HTTP_[0-9]{3}")) } ?: "CONNECT_FAILED"
                if (reason in listOf("SESSION_HTTP_401", "SESSION_HTTP_403")) desired = false
                failed(gen, reason)
            }
        }
    }

    private fun listener(gen: Int, isTelemetry: Boolean, ticket: String) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            scope.launch {
                if (gen != generation) { webSocket.cancel(); return@launch }
                if (isTelemetry) { webSocket.send("AUTH $secret"); webSocket.send("SUB 500") }
                else webSocket.send("SESSION $ticket")
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val receivedAt = SystemClock.elapsedRealtime()
            scope.launch {
                if (gen != generation) return@launch
                try {
                    require(text.length <= 16384)
                    val json = JSONObject(text)
                    // The firmware answers GATESTATUS with its own bounded gate envelope: no
                    // ESP-COMM protocol field and no ack wrapper. Parse it here, before the protocol
                    // check, and never let it masquerade as a wheel-status frame.
                    if (!isTelemetry && json.optString("result") == "GATESTATUS") {
                        dev.mibot.core.link.EspGateStatus.parse(text)?.let { gate.value = it; gateSequence = 0 }
                        return@launch
                    }
                    if (!isTelemetry) require(json.optString("protocol") == "ESP-COMM/1.1") { "UNSUPPORTED_PROTOCOL" }
                    val compactGoal = !isTelemetry && !json.has("ack") && json.optString("result") == "GOALSTATUS"
                    if (json.optString("protocol") == "ESP-COMM/1.1" && !compactGoal) updateStatus(json, receivedAt)
                    if (!isTelemetry) routeCountGoalReply(text.toByteArray(Charsets.UTF_8), countGoalReplySink)
                    if (!isTelemetry && json.optLong("at") == mutable.value.espAt && json.optLong("boot") == mutable.value.boot)
                        controlFeedbackForDiagnostics = text to receivedAt
                    val ack = json.optJSONObject("ack") ?: return@launch
                    val result = ack.optString("result")
                    // CLEARSTOP is one bounded transaction: complete the current step waiter only for
                    // the exact frame this client sent (boot is already pinned by the local session).
                    clearStepAck?.let { step ->
                        val reply = EspBleProtocol.commandReply(text.toByteArray(Charsets.UTF_8))
                        if (reply != null && reply.session == step.session && reply.epoch == step.epoch &&
                            reply.sequence == step.sequence) {
                            clearStepAck = null
                            step.deferred.complete(reply)
                        }
                    }
                    if (!isTelemetry && result == "HEARTBEAT" && ack.optBoolean("ok"))
                        lastHeartbeatAckAtMs = receivedAt
                    fun matches(number: Long) = EspLinkPolicy.matchesAck(session, epoch, number,
                        ack.optLong("session"), ack.optLong("epoch"), ack.optLong("seq"))
                    // The STOP/ESTOP frame is answered under the epoch it was *sent* with. The live
                    // `epoch` may legitimately advance on telemetry between the write and the ACK, and
                    // matching against the moving value turned a delivered STOP into STOP_ACK_TIMEOUT
                    // and tore the link down. Match the recorded pending read instead.
                    fun matchesPending(read: PendingRead) = EspLinkPolicy.matchesAck(session, read.epoch, read.sequence,
                        ack.optLong("session"), ack.optLong("epoch"), ack.optLong("seq"))
                    if (!isTelemetry) android.util.Log.i("MiBotEspCommand", "ACK epoch=${ack.optLong("epoch")} seq=${ack.optLong("seq")} ok=${ack.optBoolean("ok")} result=$result queueMs=${SystemClock.elapsedRealtime()-receivedAt}")
                    val awaitedCal = pendingCalibrationAck
                    if (!isTelemetry && awaitedCal != null && EspLinkPolicy.matchesAck(
                            awaitedCal.session, awaitedCal.epoch, awaitedCal.sequence,
                            ack.optLong("session"), ack.optLong("epoch"), ack.optLong("seq"),
                        )
                    ) {
                        pendingCalibrationAck = null
                        val ok = ack.optBoolean("ok")
                        val token = result.ifBlank { if (ok) "OK" else "REJECTED" }
                        calibrationFeedback.value = if (ok) token else "REFUSED:$token"
                        awaitedCal.deferred.complete(EspCalibrationOutcome(ok, token))
                    }
                    if (!isTelemetry && (matches(gateSequence) || matches(calibrationSequence))) {
                        // Calibration and gate commands answer with their reason token as the result.
                        // A refusal is not a link failure: surface it, then re-read the board's own
                        // state so the page never shows a switch position it merely hoped for.
                        calibrationFeedback.value = if (ack.optBoolean("ok")) result else "REFUSED:$result"
                        if (matches(gateSequence)) gateSequence = 0
                        if (matches(calibrationSequence)) calibrationSequence = 0
                        readGateStatus()
                    }
                    if (!isTelemetry && result == "SESSION" && ack.optBoolean("ok")) {
                        val issued = ack.getLong("session")
                        require(issued in 1..Int.MAX_VALUE && ack.optLong("seq") == 0L && ack.optLong("epoch") == 1L) { "INVALID_SESSION_REPLY" }
                        if (session != 0L && !sessionRefreshPending) { require(issued == session) { "SESSION_CHANGED" }; return@launch }
                        sessionRefreshPending = false
                        session = issued; seq = 0; takeoverSequence = 0; armSequence = 0; pendingMotion = 0; motionPending.clear()
                        speedSequence = 0; stopSequence = 0; wheelMaskSequence = 0; lastControlAckSequence = 0
                        pendingStatus = null; pendingStop = null
                        pendingCalibrationAck?.let {
                            pendingCalibrationAck = null
                            it.deferred.complete(EspCalibrationOutcome(false, "SESSION_RENEWED"))
                        }
                        if (mutable.value.statusResult == "PENDING") mutable.update { it.copy(statusResult = "CANCELLED_BY_SESSION_RENEW") }
                        permit = false
                        mutable.update { it.copy(session = session, motionOwned = false, motionPermit = false) }
                        sessionRenewWaiter?.let { waiter ->
                            sessionRenewWaiter = null
                            waiter.complete(issued)
                        }
                        mutable.value = mutable.value.copy(connection = "CONNECTED", controlAckAtMs = receivedAt, reconnectAttempts = 0, nextRetryAtMs = 0)
                        // B4b-11: a STOP that the old session could not carry is delivered first on
                        // the new session, before any queued work, and stays owed until its receipt
                        // proves it landed. It is never silently downgraded to "nothing happened".
                        if (stopFence.owesStop() && !clearStopTxActive) stopWith(stopOwedCommand, owedStopTag())
                        // A session that really authenticated resets the auto-reconnect backoff. Without
                        // this the counter only ever grew (`recoveryAttempt` is cleared in connectBound,
                        // which the auto-reconnect path bypasses), so one transient ACK stall parked every
                        // later retry at the capped 30 s: the link spent half of each cycle RECONNECTING
                        // and the drive pad, gated on CONNECTED, was disabled while the radio was healthy.
                        recoveryAttempt = 0
                        startRobotStatePolling(gen)
                        heartbeat?.cancel()
                        heartbeat = scope.launch { while (isActive && gen == generation) {
                            // The ESP reports full (~750B) status per request and can sustainably
                            // transmit only ~6-8 such replies/s. 100ms polling alone saturated
                            // the control socket and caused ACK_BACKPRESSURE / reconnect loops.
                            // The independent /telemetry stream supplies the live dashboard.
                            // 350ms also keeps status fresher than the 500ms manual ARM gate.
                            //
                            // While the radio is quiet the old guard (`lastControlAckSequence == seq`)
                            // sent nothing at all, so one lost frame left the link permanently stuck:
                            // the app stopped asking, never saw the radio come back, and tore the
                            // socket down two seconds later. A quiet link keeps one cheap probe a
                            // second instead — enough to notice the return without a full-reply flood.
                            val quiet = mutable.value.connection == "CONNECTED" &&
                                SystemClock.elapsedRealtime() - mutable.value.controlAckAtMs > EspLinkPolicy.DIAGNOSTIC_ACK_MS
                            // 800 ms, not 350 ms: the ESP answers ~750 B per status frame under a
                            // 40 ms write budget and can sustain only 6-8 such replies/s with an
                            // idle radio. With BLE sharing the same 2.4 GHz front end at a 15 ms
                            // connection interval that ceiling drops further, so 350 ms piled
                            // ACKs seconds behind (seen as CONTROL_ACK_STALE every few minutes).
                            // The /telemetry stream still refreshes the observation age; this
                            // cadence only has to keep the control ACK inside DIAGNOSTIC_ACK_MS.
                            delay(if (quiet) 1_500L else 800L)
                            val s = mutable.value
                            // Each frame costs the ESP a ~750 byte reply inside a 40 ms write budget; a
                            // write that cannot finish makes the firmware shut the socket. During a
                            // quiet gap keep at most one probe beyond the unacknowledged frame: the
                            // queued frames are answered when the radio returns, so stacking more
                            // only turns into a burst of full replies the ESP cannot write.
                            if (motion?.isActive != true && pendingMotion == 0L &&
                                (lastControlAckSequence == seq ||
                                 s.linkHold && seq - lastControlAckSequence < 2L ||
                                 // 2026-12-05 field: one lost ACK parked the queue and the guard
                                 // above then refused to send anything, so `receivedAt` never
                                 // advanced, the Wi-Fi proof stayed Unproven(STALE_SNAPSHOT), and
                                 // the STOP latch could never be cleared — Wi-Fi was starved by
                                 // its own backpressure. When the snapshot is already older than
                                 // the freshness window, send anyway: one extra probe costs far
                                 // less than a link that can never recover.
                                 SystemClock.elapsedRealtime() - s.receivedAt > 2_000L))
                                send(if (s.motionOwned || stoppedOwnership(s)) "HEARTBEAT" else "STATUS")
                        } }
                        // SESSION authenticates this transport but must not acquire motion ownership.
                        // BLE and Wi-Fi may stay connected together; only DualLinkController sends
                        // TAKEOVER after the operator starts a fresh manual gesture.
                        android.util.Log.i("MiBotEspCommand",
                            "SESSION_AUTHENTICATED_NO_OWNER session=$session owner=${mutable.value.owner}")
                    }
                    if (!isTelemetry && ack.optLong("session") == session && ack.optLong("epoch") == epoch &&
                        ack.optLong("seq") in (lastControlAckSequence + 1)..seq) {
                        lastControlAckSequence = ack.optLong("seq")
                        mutable.update { it.copy(controlAckAtMs = receivedAt) }
                    }
                    pendingStatus?.let { request ->
                        if (!isTelemetry && EspLinkPolicy.matchesAck(session, request.epoch, request.sequence, ack.optLong("session"), ack.optLong("epoch"), ack.optLong("seq")) && request.epoch == epoch) {
                            pendingStatus = null
                            mutable.update { it.copy(statusResult = if (ack.optBoolean("ok") && result == "STATUS") "ESP_ACK_STATUS" else "STATUS_REJECTED",
                                roundTripMs = (receivedAt - request.at).coerceAtLeast(0)) }
                        }
                    }
                    if (!isTelemetry && pendingStop?.let { it.sequence == stopSequence && matchesPending(it) } == true) {
                        val at = pendingStop?.at
                        pendingStop = null
                        if (at != null) mutable.value = mutable.value.copy(roundTripMs = (receivedAt - at).coerceAtLeast(0))
                        val accepted = ack.optBoolean("ok") && result == "STOP"
                        if (accepted) stopFence.confirmStop()
                        val gen = stopFence.current()
                        mutable.value = mutable.value.copy(
                            stopAck = if (accepted) "ESP_ACK_STOP" else "STOP_REJECTED",
                            stopAckGeneration = if (accepted) gen else 0,
                            stopOwed = stopFence.owesStop())
                    }
                    if (!isTelemetry && estopSequence != 0L && pendingStop?.let { it.sequence == estopSequence && matchesPending(it) } == true) {
                        val at = pendingStop?.at
                        pendingStop = null
                        estopSequence = 0
                        if (at != null) mutable.update { it.copy(roundTripMs = (receivedAt - at).coerceAtLeast(0)) }
                        val accepted = ack.optBoolean("ok") && result == "ESTOP"
                        if (accepted) stopFence.confirmStop()
                        val gen = stopFence.current()
                        mutable.value = mutable.value.copy(
                            stopAck = if (accepted) "ESP_ACK_ESTOP" else "ESTOP_REJECTED:$result",
                            stopAckGeneration = if (accepted) gen else 0,
                            stopOwed = stopFence.owesStop(),
                            estopLatched = if (accepted) true else mutable.value.estopLatched,
                            estopLatchReason = if (accepted) "ESTOP" else mutable.value.estopLatchReason)
                    }
                    // Any refusal that names the latch is evidence even when it answers an ARM/TAKEOVER.
                    if (!isTelemetry && result == "ESTOP_LATCHED") {
                        mutable.update { it.copy(estopLatched = true, estopLatchReason = if (it.estopLatchReason == "UNKNOWN" || it.estopLatchReason == "NONE") "ESTOP" else it.estopLatchReason) }
                    }
                    if (!isTelemetry && matches(takeoverSequence)) {
                        takeoverSequence = 0
                        // The ESP is the arbiter: it answers OWNER_ACTIVE while the incumbent still
                        // holds a live lease, so a refused hand-over simply means "not yet".
                        if (ack.optBoolean("ok") && result == "TAKEOVER") {
                            permit = false
                            mutable.update { it.copy(motionOwned = true, motionPermit = false, error = "", espEpoch = epoch) }
                        } else {
                            mutable.update { it.copy(error = "TAKEOVER_$result", motionOwned = false) }
                            if (result == "RETIRED_SESSION" && !sessionRefreshPending) {
                                sessionRefreshPending = control?.send("SESSION_RENEW") == true
                            }
                        }
                    }
                    if (!isTelemetry && matches(speedSequence)) {
                        if (!ack.optBoolean("ok")) { stop(); mutable.update { it.copy(error = "SPEED_REJECTED:$result") } }
                    }
                    if (!isTelemetry && matches(wheelMaskSequence)) {
                        wheelMaskSequence = 0
                        pendingWheelMask = null
                        mutable.update { it.copy(
                            wheelModeResult = if (ack.optBoolean("ok") && result == "WHEELMASK") "WHEELMASK_OK"
                            else "WHEELMASK_REJECTED:$result",
                            error = if (ack.optBoolean("ok")) "" else "WHEELMASK_REJECTED:$result",
                        ) }
                    }
                    if (!isTelemetry && matches(armSequence)) {
                        armSequence = 0
                        permit = ack.optBoolean("ok") && result == "ARM" && mutable.value.enabled && mutable.value.armed
                        mutable.update { it.copy(motionPermit = permit) }
                        if (!permit) mutable.update { it.copy(error = "ARM_REJECTED:$result") }
                    }
                    val motionRead = motionPending[ack.optLong("seq")]
                    if (!isTelemetry && motionRead != null && motionRead.epoch == epoch &&
                        EspLinkPolicy.matchesAck(session, motionRead.epoch, motionRead.sequence,
                            ack.optLong("session"), ack.optLong("epoch"), ack.optLong("seq"))) {
                        val command = pendingMotionCommand
                        if (receivedAt - motionRead.at !in 0..250) {
                            stop(); mutable.update { it.copy(error = "${command}_ACK_TIMEOUT") }; return@launch
                        }
                        motionPending.remove(motionRead.sequence)
                        pendingMotion = motionPending.keys.lastOrNull() ?: 0L
                        if (!ack.optBoolean("ok") || result != command) {
                            stop(); mutable.update { it.copy(error = "${command}_REJECTED:$result") }
                        } else {
                            // Evidence: this is the only moment we know a lease was really accepted.
                            lastMotionAckAtMs = receivedAt
                        }
                    }
                } catch (error: Exception) {
                    val reason = error.message?.takeIf { it in setOf("BOOT_CHANGED", "SESSION_CHANGED", "INVALID_SESSION_REPLY", "UNSUPPORTED_PROTOCOL") } ?: "INVALID_ESP_REPLY"
                    failed(gen, reason)
                }
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { scope.launch {
            if (isTelemetry) telemetryUnavailable(gen, webSocket, "CLOSED_$code") else failed(gen, "SOCKET_CLOSED")
        } }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { scope.launch {
            if (isTelemetry) telemetryUnavailable(gen, webSocket, "CLOSED_$code") else failed(gen, "SOCKET_CLOSED")
        } }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { scope.launch {
            if (gen != generation) return@launch
            val failure = "${t.javaClass.simpleName}:HTTP_${response?.code ?: 0}"
            if (isTelemetry) telemetryUnavailable(gen, webSocket, failure)
            else {
                mutable.update { it.copy(socketFailure = "CONTROL:$failure") }
                failed(gen, "SOCKET_FAILED")
            }
        } }
    }

    private fun telemetryUnavailable(gen: Int, webSocket: WebSocket, detail: String) {
        if (gen != generation || telemetry !== webSocket) return
        telemetry = null; webSocket.cancel()
        mutable.update { it.copy(socketFailure = "TELEMETRY:$detail") }
        // Control ACKs contain full wheel status; their existing freshness/timeout gates still apply.
        if (permit || armSequence != 0L || pendingMotion != 0L) stop()
    }

    private fun updateStatus(json: JSONObject, receivedAt: Long) {
        val boot = json.getLong("boot"); require(boot in 1..0xffffffffL)
        if (mutable.value.receivedAt > 0 && boot != mutable.value.boot) {
            // ESP restarted. Everything authorized under the previous boot is void: the odometry
            // epoch, the motion permit and the settled STOP counter all belong to the dead boot.
            // This used to `require(boot == mutable.value.boot) { "BOOT_CHANGED" }`, which threw
            // and left the cache pinned to the previous boot. On 2026-12-05 that produced a run
            // authorised against boot=1884886991 / stopCounter=15 while the ESP was actually at
            // 1926085292 / 0, so the first sweep read as an external STOP and exploration died
            // after two goals. Reset and carry on with the new boot instead of rejecting it.
            android.util.Log.w("MiBotEspCommand",
                "ESP_BOOT_CHANGED previous=${mutable.value.boot} current=$boot, resetting state")
            epoch = 1
            permit = false
            motion?.cancel()
            pendingMotion = 0
            motionPending.clear()
            mutable.update { it.copy(motionPermit = false, stopCounter = null) }
        }
        val at = json.getLong("at"); require(at in 0..0xffffffffL)
        // A faster HTTP sample is only a conservative clock bound, never ownership or motion proof.
        httpClock?.let { if (it.first == boot) clockOffset = maxOf(clockOffset, it.second); httpClock = null }
        clockOffset = maxOf(clockOffset, at - receivedAt)
        if (mutable.value.receivedAt > 0 && ((at - mutable.value.espAt) and 0xffffffffL) > 0x7fffffffL) return
        val reportedEpoch = json.optLong("epoch").coerceAtLeast(1)
        if (json.optLong("ownerSession") == session && session > 0 && reportedEpoch > epoch) {
            epoch = json.getLong("epoch"); permit = false; motion?.cancel(); pendingMotion = 0; motionPending.clear()
            mutable.update { it.copy(motionPermit = false) }
        }
        epoch = maxOf(epoch, reportedEpoch)
        val counts = json.getJSONArray("counts"); val pwm = json.getJSONArray("pwm")
        require(counts.length() == 4 && pwm.length() == 4)
        val duties = (0..3).map { pwm.getInt(it).also { v -> require(v in -255..255) } }
        mutable.update { it.copy(firmware = json.getString("firmware"), ip = json.getString("ip"),
            owner = json.getString("owner"), ownerSession = json.optLong("ownerSession"), espEpoch = reportedEpoch,
            stopCounter = if (json.has("stopCounter")) json.getLong("stopCounter").also { require(it in 0..0xffffffffL) } else null,
            motionOwned = it.motionOwned && json.optString("owner") == "WIFI" && json.optLong("ownerSession") == session, ble = if (json.has("bleReady") && json.has("bleConnections"))
                "ready=${json.getBoolean("bleReady")} connections=${json.getInt("bleConnections")}" else "UNKNOWN",
            counts = (0..3).map { counts.getLong(it) }, pwm = duties, enabled = json.getBoolean("enabled"),
            armed = json.getBoolean("armed"), boot = boot, espAt = at, fault = json.getBoolean("fault"),
            watchdogExpired = json.getBoolean("watchdogExpired"),
            hil = if (json.has("hil")) json.getBoolean("hil") else null,
            measuredCps = speedNumbers(json, "measuredCps"), targetCps = speedNumbers(json, "targetCps"),
            speedFault = json.optJSONArray("speedFault")?.takeIf { it.length() == 4 }
                ?.let { array -> (0..3).map { array.getString(it).take(48) } } ?: emptyList(),
            wheelDisabled = json.optJSONArray("disabled")?.takeIf { it.length() == 4 }
                ?.let { array -> (0..3).map { array.optBoolean(it, false) } } ?: emptyList(),
            wheelMask = json.optInt("wheelMask", 0).coerceIn(0, 15),
            degraded = json.optBoolean("degraded", false),
            autoSuspect = json.optInt("autoSuspect", 0).coerceIn(0, 15),
            wheelMaskKnown = json.has("wheelMask"),
            speedAvailable = json.optBoolean("speedAvailable", false), speedHealthy = json.optInt("speedHealthy", 0),
            manualPwmCeiling = json.optInt("manualPwmCeiling", 255).also { require(it in 0..255) },
            estopLatched = json.optJSONObject("estop")?.let { it.optBoolean("latched", false) },
            estopLatchReason = json.optJSONObject("estop")?.optString("reason", "UNKNOWN") ?: "UNKNOWN",
            // Batch-1 attribution: optional, typed, and null when this firmware does not report it.
            estopReason = json.optJSONObject("estop")?.let { estop ->
                if (estop.has("reason")) estop.optString("reason").takeIf { it.length in 1..40 } else null
            } ?: it.estopReason,
            latchSeq = json.optJSONObject("estop")?.let { estop ->
                if (estop.has("seq")) estop.optLong("seq").takeIf { seq -> seq in 0..Int.MAX_VALUE.toLong() } else null
            } ?: it.latchSeq,
            latchSource = json.optJSONObject("estop")?.let { estop ->
                if (estop.has("source")) estop.optString("source").takeIf { it.length in 1..24 } else null
            } ?: it.latchSource,
            latchAtMs = json.optJSONObject("estop")?.let { estop ->
                if (estop.has("atMs")) estop.optLong("atMs").takeIf { atMs -> atMs in 0..0xffffffffL } else null
            } ?: it.latchAtMs,
            // WP-C2: C1 attribution is optional; absent means unknown, never a fabricated value.
            firmwareBootId = if (json.has("bootId")) json.optLong("bootId").takeIf { v -> v in 0..0xffffffffL } else null,
            activeGoalId = if (json.has("activeGoalId")) json.optLong("activeGoalId").takeIf { v -> v in 0..0xffffffffL } else null,
            lastFinishedGoalId = if (json.has("lastFinishedGoalId")) json.optLong("lastFinishedGoalId").takeIf { v -> v in 0..0xffffffffL } else null,
            lastGoalSuccess = if (json.has("lastGoalSuccess")) json.optBoolean("lastGoalSuccess") else null,
            lastGoalReason = if (json.has("lastGoalReason")) json.optString("lastGoalReason").takeIf { s -> s.isNotBlank() } else null,
            lastStopPath = if (json.has("lastStopPath")) json.optString("lastStopPath").takeIf { s -> s.isNotBlank() } else null,
            lastStopOrigin = if (json.has("lastStopOrigin")) json.optString("lastStopOrigin").takeIf { s -> s.isNotBlank() } else null,
            lastStopDetail = if (json.has("lastStopDetail")) json.optString("lastStopDetail").takeIf { s -> s.isNotBlank() } else null,
            receivedAt = EspLinkPolicy.receivedAt(it.espAt, it.receivedAt, at, receivedAt),
            samples = it.samples + 1) }
        if (permit && mutable.value.watchdogExpired) stop()
        // A lost WHEELMASK ACK is confirmed by the next STATUS instead of leaving the UI on
        // "waiting" forever. Only the exact requested mask counts as success.
        pendingWheelMask?.let { requested ->
            if (mutable.value.wheelMaskKnown && mutable.value.wheelMask == requested) {
                pendingWheelMask = null
                mutable.update { it.copy(wheelModeResult = "WHEELMASK_OK") }
            }
        }
        if (permit && (!mutable.value.motionOwned || !mutable.value.armed || !mutable.value.enabled || mutable.value.fault || mutable.value.owner != "WIFI")) {
            permit = false; motion?.cancel(); pendingMotion = 0; motionPending.clear(); mutable.update { it.copy(motionPermit = false) }
        }
    }

    /**
     * The firmware's per-wheel float arrays (`measuredCps`/`targetCps`). Anything that is not exactly
     * four finite numbers is dropped as a whole: a partial list would let the UI pair a number with the
     * wrong wheel, and a made-up fourth value is worse than "unknown".
     */
    private fun speedNumbers(json: JSONObject, key: String): List<Double> {
        val values = json.optJSONArray(key)?.takeIf { it.length() == 4 } ?: return emptyList()
        val parsed = (0..3).map { runCatching { values.getDouble(it) }.getOrNull() }
        return if (parsed.all { it != null && it.isFinite() }) parsed.filterNotNull() else emptyList()
    }

    private fun send(command: String): Long {
        if (session == 0L) return 0
        val number = allocateSequence()
        android.util.Log.i("MiBotEspCommand", "TX epoch=$epoch seq=$number $command")
        return sendDeclared(number, command)
    }

    /**
     * Put one frame on the socket under an already allocated sequence.
     *
     * The number must come from [allocateSequence]: every control frame shares the firmware's
     * single per-session counter, and a second counter would duplicate or reorder numbers.
     */
    private fun sendDeclared(number: Long, command: String, frameEpoch: Long = epoch): Long {
        if (session == 0L || number <= 0L) return 0
        if (number > Int.MAX_VALUE || !(control?.send("W1 $session $frameEpoch $number $command") ?: false)) {
            failed(generation, "SEND_FAILED")
            return 0
        }
        return number
    }

    /**
     * One sequence space for every frame on the control socket.
     *
     * The firmware answers `STALE` to any frame whose `seq` is not greater than the last one it
     * accepted, and that counter is shared by STATUS, HEARTBEAT and the count-goal frames. A count
     * goal therefore cannot use a private counter: the app's own heartbeat would advance the firmware
     * past it. Motion and the socket callbacks both allocate here, under one lock.
     */
    @Synchronized
    private fun allocateSequence(): Long = ++seq

    /** The link's next W1 sequence, for [dev.mibot.core.motion.CountGoalDriver]. */
    fun allocateCountGoalSequence(): Long = allocateSequence()

    // ---- EspCountGoalControl -------------------------------------------------

    /** The identity a count goal may be authorised under, or null when the link is not usable. */
    override fun identity(): CountGoalIdentity? {
        val s = mutable.value
        if (s.connection != "CONNECTED" || s.boot <= 0 || s.session <= 0 || s.espEpoch <= 0) return null
        return CountGoalIdentity(boot = s.boot, session = s.session, epoch = s.espEpoch)
    }

    /**
     * Put one complete `W1 <session> <epoch> <seq> …` frame on the control socket.
     *
     * The frame's sequence is allocated by [allocateCountGoalSequence] before the driver builds it, so
     * it is sent exactly as declared — this method never renumbers. It refuses a frame whose identity
     * is not the live one: a goal authorised under a stale session/epoch would be answered by a body
     * that no longer exists.
     */
    override fun sendFrame(frame: String): Long {
        val live = identity() ?: return 0L
        val tokens = frame.trim().split(' ')
        if (tokens.size < 5 || tokens[0] != "W1") return 0L
        val session = tokens[1].toLongOrNull() ?: return 0L
        val epoch = tokens[2].toLongOrNull() ?: return 0L
        val sequence = tokens[3].toLongOrNull() ?: return 0L
        if (session != live.session || epoch != live.epoch || sequence !in 1..Int.MAX_VALUE.toLong()) return 0L
        val socket = control ?: return 0L
        android.util.Log.i("MiBotEspCommand", "TX epoch=$epoch seq=$sequence ${tokens[4]}")
        return if (socket.send(frame)) sequence else 0L
    }

    override fun reportedStopCounter(): Long? = mutable.value.stopCounter

    /**
     * The firmware millisecond clock for a motion expiry.
     *
     * [clockOffset] is the latest conservative bound between the ESP's `at` and the local receive
     * time, exactly the value the manual DRIVE expiry already uses. Before any telemetry sample it
     * is unknown, and a count goal must be refused instead of being sent with the Android clock.
     */
    override fun firmwareNowMs(): Long? {
        if (clockOffset == Long.MIN_VALUE) return null
        return (SystemClock.elapsedRealtime() + clockOffset) and 0xffffffffL
    }

    /** Cut output now; never waits for the acknowledgement. */
    override fun cutNow() { stop() }
    fun query() {
        if (mutable.value.connection != "CONNECTED" || pendingStatus != null) return
        val at = SystemClock.elapsedRealtime(); val number = send("STATUS")
        if (number > 0) { pendingStatus = PendingRead(number, epoch, at); mutable.update { it.copy(statusResult = "PENDING") } }
    }

    /**
     * Read the board's runtime count-gate and stored calibration snapshot (`GATESTATUS`).
     *
     * Read-only: it cannot open the gate or move a wheel, which is why the page may call it freely.
     */
    fun readGateStatus() {
        if (mutable.value.connection != "CONNECTED" || session == 0L) return
        gateSequence = send("GATESTATUS")
        if (gateSequence == 0L) calibrationFeedback.value = "SEND_FAILED"
    }

    /**
     * Store one wheel's calibration on the board. [asserted] is the operator's claim that the values are
     * measured, not a permission to move: the firmware closes the count gate on every write.
     */
    fun writeWheelCalibration(wheel: String, cpr: Int, diameterMm: Int, compensationPermille: Int,
                              asserted: Boolean): Boolean =
        sendCalibration { seq -> dev.mibot.core.link.EspLinkProtocol.calibrateWheel(
            session, epoch, seq, wheel, cpr, diameterMm, compensationPermille, asserted) }

    /** Ask the stored record to request (or stop requesting) closed-loop motion. */
    fun setCalibrationMode(closedLoop: Boolean): Boolean =
        sendCalibration { seq -> dev.mibot.core.link.EspLinkProtocol.calibrationMode(session, epoch, seq, closedLoop) }

    /** Drop the stored record back to the initial estimates; every "asserted" bit is lost. */
    fun resetStoredCalibration(): Boolean =
        sendCalibration { seq -> dev.mibot.core.link.EspLinkProtocol.resetCalibration(session, epoch, seq) }

    /** 逐轮等待 ESP ACK 并设置模式，全部获板端确认才返回 ok=true；失败立即中止并重读板端状态。 */
    suspend fun saveWheelCalibrationAwait(
        cpr: List<Int>,
        diameterMm: List<Int>,
        compensationPermille: List<Int>,
        asserted: Boolean,
        closedLoop: Boolean = true,
    ): EspCalibrationOutcome = calibrationMutex.withLock {
        CalibrationSequenceRunner.saveAll(
            cpr = cpr,
            diameterMm = diameterMm,
            compensationPermille = compensationPermille,
            asserted = asserted,
            closedLoop = closedLoop,
            sendWheel = { wheel, c, d, p, a ->
                sendCalibrationAwaitAck { reqSession, reqEpoch, seq ->
                    dev.mibot.core.link.EspLinkProtocol.calibrateWheel(reqSession, reqEpoch, seq, wheel, c, d, p, a)
                }
            },
            sendMode = { enabled ->
                sendCalibrationAwaitAck { reqSession, reqEpoch, seq ->
                    dev.mibot.core.link.EspLinkProtocol.calibrationMode(reqSession, reqEpoch, seq, enabled)
                }
            },
            refreshGate = { readGateStatus() },
        )
    }

    /** 等待 ESP 确认恢复未测量候选后再返回，并重读板端闸门状态。 */
    suspend fun resetStoredCalibrationAwait(): EspCalibrationOutcome = calibrationMutex.withLock {
        CalibrationSequenceRunner.resetAll(
            sendReset = {
                sendCalibrationAwaitAck { reqSession, reqEpoch, seq ->
                    dev.mibot.core.link.EspLinkProtocol.resetCalibration(reqSession, reqEpoch, seq)
                }
            },
            refreshGate = { readGateStatus() },
        )
    }

    private suspend fun sendCalibrationAwaitAck(
        build: (session: Long, epoch: Long, seq: Long) -> dev.mibot.core.link.EspLinkProtocol.Build,
    ): EspCalibrationOutcome {
        val reqSession = session
        val reqEpoch = epoch
        if (mutable.value.connection != "CONNECTED" || reqSession == 0L) {
            calibrationFeedback.value = "NOT_CONNECTED"
            return EspCalibrationOutcome(false, "NOT_CONNECTED")
        }
        val next = allocateSequence()
        val built = build(reqSession, reqEpoch, next) as? dev.mibot.core.link.EspLinkProtocol.Build.Ok ?: run {
            calibrationFeedback.value = "REFUSED:LOCAL_RANGE"
            return EspCalibrationOutcome(false, "LOCAL_RANGE")
        }
        val command = built.text.removePrefix("W1 $reqSession $reqEpoch $next ")
        val waiter = PendingCalibrationAck(reqSession, reqEpoch, next, CompletableDeferred())
        pendingCalibrationAck = waiter
        try {
            val sent = sendDeclared(next, command, reqEpoch)
            if (sent == 0L) {
                calibrationFeedback.value = "SEND_FAILED"
                return EspCalibrationOutcome(false, "SEND_FAILED")
            }
            val outcome = withTimeoutOrNull(EspLinkPolicy.DIAGNOSTIC_ACK_MS) { waiter.deferred.await() }
            if (outcome == null) {
                calibrationFeedback.value = "ACK_TIMEOUT"
                return EspCalibrationOutcome(false, "ACK_TIMEOUT")
            }
            return outcome
        } finally {
            if (pendingCalibrationAck === waiter) pendingCalibrationAck = null
        }
    }

    /**
     * Open/close the runtime count-gate switch.
     *
     * Opening is refused by the firmware unless its own preconditions hold (build ceiling, hardware
     * ready, no fault, watchdog not expired, all four wheels calibrated). This method never pre-empts
     * that decision and never retries: the refusal token is surfaced and the gate state is re-read.
     */
    fun openCountGate(): Boolean = sendGate("GATEOPEN")
    fun closeCountGate(): Boolean = sendGate("GATECLOSE")

    private fun sendGate(command: String): Boolean {
        if (mutable.value.connection != "CONNECTED" || session == 0L) return false
        gateSequence = send(command)
        if (gateSequence == 0L) { calibrationFeedback.value = "SEND_FAILED"; return false }
        return true
    }

    /**
     * Calibration frames are built by the shared codec and sent through the same sequence space as
     * every other control frame, so the board's `seq` monotonicity check applies to them too.
     */
    private fun sendCalibration(build: (Long) -> dev.mibot.core.link.EspLinkProtocol.Build): Boolean {
        if (mutable.value.connection != "CONNECTED" || session == 0L) return false
        // Allocate once and send the frame under that exact number. A speculative `seq + 1`
        // could be overtaken by the heartbeat while the frame is being built.
        val next = allocateSequence()
        val built = build(next) as? dev.mibot.core.link.EspLinkProtocol.Build.Ok ?: run {
            calibrationFeedback.value = "REFUSED:LOCAL_RANGE"
            return false
        }
        val command = built.text.removePrefix("W1 $session $epoch $next ")
        calibrationSequence = sendDeclared(next, command)
        if (calibrationSequence == 0L) { calibrationFeedback.value = "SEND_FAILED"; return false }
        return true
    }
    /** Ordinary STOP. The caller tag is mandatory (WP-C2): no App STOP is ever sent anonymously. */
    fun stop(callerTag: StopCallerTag, detail: String? = null) = stopWith("STOP", callerTag, detail)
    /**
     * The single ESTOP entry of the Wi-Fi transport, with the caller and reason in the log line.
     * `count` is monotonic per client so two near-identical presses can be told apart.
     */
    fun sendEstop(callerTag: StopCallerTag, reason: String) {
        val count = estopTxCount.incrementAndGet()
        android.util.Log.i("MiBotEspCommand",
            "ESTOP_TX tag=${callerTag.name} reason=$reason count=$count endpoint=$endpoint session=$session epoch=$epoch")
        stopWith("ESTOP", callerTag, reason)
    }
    /**
     * E-stop latch. Ordinary [stop] must keep its ①/② meaning, so this is the only Wi-Fi path that
     * sends `ESTOP`; `CLEARSTOP` is the only way back out and it never ARM's.
     */
    fun emergencyStop(callerTag: StopCallerTag, detail: String = "OPERATOR") =
        sendEstop(callerTag, detail)

    /**
     * Internal local-safety STOP (ACK timeout, rejected frame, watchdog, telemetry loss).
     * It is still attributed: the verdict has no separate runtime-failure tag, so these map to
     * [StopCallerTag.TRANSPORT_TIMEOUT] with the concrete detail in the trace.
     */
    private fun stopLocalSafety(detail: String) =
        stopWith("STOP", StopCallerTag.TRANSPORT_TIMEOUT, detail)
    /** Tag of the STOP this session still owes, so a reconnect replays it with its original caller. */
    private fun owedStopTag(fallback: StopCallerTag = StopCallerTag.TRANSPORT_TIMEOUT): StopCallerTag =
        stopOwedCallerTag ?: fallback
    /** The one internal no-arg STOP entry; always attributed, never anonymous. */
    private fun stop() = stopLocalSafety("LOCAL_SAFETY")
    private fun stopWith(command: String, callerTag: StopCallerTag, detail: String? = null) {
        stopOwedCallerTag = callerTag
        traceStop("WIFI", command, callerTag, detail)
        // A pending CLEARSTOP must not outlive a new emergency: its late ACK could visibly unlatch a
        // board that the ESTOP just latched. A new STOP/ESTOP also cancels the transaction, and its
        // guard generation makes a late STATUS readback report CANCELLED, never CLEARED.
        val clearWasActive = clearStopTxActive
        clearStopGuardStopGen++
        clearStopTxActive = false
        clearStopTxJob?.cancel(); clearStopTxJob = null
        clearStepAck?.let { it.deferred.complete(null); clearStepAck = null }
        if (clearWasActive) mutable.update { it.copy(estopClearResult = "CANCELLED_NEW_LATCH") }
        synchronized(finiteGoalLock) { if (finiteGoalInFlight) stopDuringFiniteGoal = true }
        controlFeedbackForDiagnostics = null
        motion?.cancel(); motion = null; holdTarget = null; permit = false; pendingMotion = 0; motionPending.clear(); armSequence = 0
        epoch++; pendingStatus = null
        val stopGen = stopFence.current()
        stopFence.requestStop(stopGen)
        stopOwedCommand = command
        if (mutable.value.statusResult == "PENDING") mutable.value = mutable.value.copy(statusResult = "CANCELLED_BY_STOP")
        mutable.value = mutable.value.copy(stopAck = "SENT_NOT_ACKNOWLEDGED", motionPermit = false, motionOwned = false,
            stopGeneration = stopGen, stopAckGeneration = 0, stopOwed = true)
        if (session != 0L) {
            val at = SystemClock.elapsedRealtime()
            val number = send(command)
            if (command == "ESTOP") estopSequence = number else stopSequence = number
            if (number > 0) pendingStop = PendingRead(number, epoch, at)
            else requestHttpStop(callerTag, command, stopGen, detail)
        }
        else {
            telemetry?.send(command)
            requestHttpStop(callerTag, command, stopGen, detail)
        }
    }

    /** WP-C2 evidence: one line per STOP/ESTOP transmission, before anything can fail. */
    private fun traceStop(transport: String, verb: String, callerTag: StopCallerTag, detail: String?) {
        val state = mutable.value
        stopTrace.record(
            StopAttribution(
                tsMs = SystemClock.elapsedRealtime(),
                transport = transport,
                verb = verb,
                callerTag = callerTag,
                stopCounterBefore = state.stopCounter,
                // `state.boot` is the encoder boot (epoch identity), not the C1 random bootId.
                // A link that did not report `bootId` leaves it null rather than mislabelling.
                bootId = state.firmwareBootId,
                detail = detail,
            ),
        )
    }

    /**
     * The single explicit release of the firmware latch — one bounded transaction per tap.
     *
     * A plain Wi-Fi `SESSION` authenticates the socket; it does not establish the firmware's
     * `controller.session_`, which is why a board could answer CLEARSTOP with `SESSION` while the
     * App believed it had a session. The release therefore validates the *board's* session from a
     * fresh STATUS read, rebuilds the local nonce only when it is stale, and then runs
     * `HELLO` → `HEARTBEAT` → `CLEARSTOP`. The whole exchange is capped at
     * [EspClearStopPolicy.TOTAL_BUDGET_MS], has at most one rebuild and one replay, and every
     * deterministic refusal is final. It never ARM's and never resumes motion.
     */
    fun clearEmergencyStop(expectedLatched: Boolean = true): Boolean = requestClearStop(expectedLatched)

    fun requestClearStop(expectedLatched: Boolean = true): Boolean {
        val current = mutable.value
        // B1b-08/B4b-01 残余: the release must refer to the latch the board last reported. Unknown is
        // refused rather than assumed clear; the board stays latched either way.
        when (val verdict = LatchClearRules.check(current.connection == "CONNECTED",
            current.estopLatched, expectedLatched)) {
            is LatchClearVerdict.Refused -> {
                mutable.value = current.copy(estopClearResult = verdict.reason); return false
            }
            LatchClearVerdict.Allowed -> Unit
        }
        // One tap, one transaction. A second tap while one is in flight is ignored instead of
        // queueing a background replay the firmware never asked for.
        if (clearStopTxJob?.isActive == true) return false
        val guard = clearStopGuardStopGen
        clearStopTxActive = true
        clearStopInitialLatchSeq = current.latchSeq
        clearStopTxJob = scope.launch {
            try {
                val token = runClearStopTransaction(guard)
                publishClearStopResult(token, guard)
            } finally {
                clearStopTxActive = false
            }
        }
        return true
    }

    /** Runs inside the 5 s budget; every wait is a hard ceiling, never an unbounded retry. */
    private suspend fun runClearStopTransaction(guard: Long): String {
        val initialSeq = clearStopInitialLatchSeq
        mutable.update { it.copy(estopClearResult = "PENDING") }
        // Reserve one bounded STATUS read for the failure readback, so the whole gesture still ends
        // inside the 5 s cap even when the exchange itself times out.
        val outcome = withTimeoutOrNull(EspClearStopPolicy.TOTAL_BUDGET_MS - EspClearStopPolicy.STATUS_READ_TIMEOUT_MS) {
            var rebuilds = 0
            while (true) {
                if (guard != clearStopGuardStopGen) return@withTimeoutOrNull "CANCELLED_NEW_LATCH"
                if (mutable.value.connection != "CONNECTED") return@withTimeoutOrNull "LINK_DOWN"
                val status = readStatusProbe()
                    ?: return@withTimeoutOrNull finalizeClearStopFailure("STATUS_UNAVAILABLE", initialSeq)
                val sessionVerdict = EspClearStopPolicy.sessionVerdict(
                    localSession = session, localBoot = mutable.value.boot,
                    statusBoot = status.optLong("boot"),
                    statusOwnerSession = status.optLong("ownerSession"),
                    owner = status.optString("owner", "NONE"),
                    lastStatusAtMs = mutable.value.receivedAt,
                    nowMs = SystemClock.elapsedRealtime(),
                    lastHeartbeatAckAtMs = lastHeartbeatAckAtMs,
                )
                when (sessionVerdict) {
                    EspClearStopPolicy.SessionVerdict.EXTERNAL_SERIAL ->
                        return@withTimeoutOrNull "OWNER_EXTERNAL_SERIAL"
                    EspClearStopPolicy.SessionVerdict.EXTERNAL_BLE ->
                        return@withTimeoutOrNull "OWNER_EXTERNAL_BLE"
                    EspClearStopPolicy.SessionVerdict.BOOT_CHANGED ->
                        return@withTimeoutOrNull "BOOT_CHANGED"
                    EspClearStopPolicy.SessionVerdict.RENEW -> {
                        val ownerSession = status.optLong("ownerSession")
                        if (rebuilds >= EspClearStopPolicy.MAX_SESSION_REBUILDS &&
                            ownerSession != 0L && ownerSession != session)
                            return@withTimeoutOrNull "SESSION_MISMATCH"
                        if (rebuilds >= EspClearStopPolicy.MAX_SESSION_REBUILDS) {
                            // One rebuild already happened; a zero ownerSession is exactly what HELLO
                            // is for, so continue instead of spending a second rebuild.
                        } else {
                            if (!renewSessionForClearStop())
                                return@withTimeoutOrNull "SESSION_FAILED"
                            rebuilds++
                            continue
                        }
                    }
                    EspClearStopPolicy.SessionVerdict.READY -> Unit
                }
                if (guard != clearStopGuardStopGen) return@withTimeoutOrNull "CANCELLED_NEW_LATCH"
                // HELLO is the operation that writes controller.session_/source; the socket SESSION
                // never did, which is the mechanism behind CLEARSTOP -> SESSION on real hardware.
                val hello = sendClearStep("HELLO") { sid, e, q -> EspLinkProtocol.hello(sid, e, q) }
                    ?: return@withTimeoutOrNull finalizeClearStopFailure("HELLO_TIMEOUT", initialSeq)
                if (hello.result == "SESSION" || hello.result == "RETIRED_SESSION" || hello.result == "STALE") {
                    if (rebuilds >= EspClearStopPolicy.MAX_SESSION_REBUILDS || !renewSessionForClearStop())
                        return@withTimeoutOrNull finalizeClearStopFailure(hello.result, initialSeq)
                    rebuilds++
                    continue
                }
                if (!hello.ok || hello.result != "HELLO")
                    return@withTimeoutOrNull finalizeClearStopFailure(hello.result ?: "HELLO_REJECTED", initialSeq)
                // A heartbeat proves the lease this owner just claimed is live before the release.
                val heartbeat = sendClearStep("HEARTBEAT") { sid, e, q -> EspLinkProtocol.heartbeat(sid, e, q) }
                    ?: return@withTimeoutOrNull finalizeClearStopFailure("HEARTBEAT_TIMEOUT", initialSeq)
                if (!heartbeat.ok || heartbeat.result != "HEARTBEAT")
                    return@withTimeoutOrNull finalizeClearStopFailure(heartbeat.result ?: "HEARTBEAT_REJECTED", initialSeq)
                if (guard != clearStopGuardStopGen) return@withTimeoutOrNull "CANCELLED_NEW_LATCH"
                val reply = sendClearStep("CLEARSTOP") { sid, e, q -> EspLinkProtocol.clearStop(sid, e, q) }
                    ?: return@withTimeoutOrNull finalizeClearStopFailure("CLEARSTOP_TIMEOUT", initialSeq)
                when (val verdict = EspClearStopPolicy.classify(reply.result, reply.ok)) {
                    EspClearStopPolicy.Verdict.CLEARED ->
                        return@withTimeoutOrNull reply.result ?: "STOPCLEARED"
                    EspClearStopPolicy.Verdict.CLEARED_EXTERNALLY -> return@withTimeoutOrNull "CLEARED_EXTERNALLY"
                    EspClearStopPolicy.Verdict.CANCELLED_NEW_LATCH -> return@withTimeoutOrNull "CANCELLED_NEW_LATCH"
                    EspClearStopPolicy.Verdict.SESSION_CLASS -> {
                        if (rebuilds >= EspClearStopPolicy.MAX_SESSION_REBUILDS || !renewSessionForClearStop())
                            return@withTimeoutOrNull finalizeClearStopFailure(reply.result ?: "SESSION_FAILED", initialSeq)
                        rebuilds++
                        continue
                    }
                    EspClearStopPolicy.Verdict.DETERMINISTIC_REFUSAL,
                    EspClearStopPolicy.Verdict.OWNER_BLOCKED,
                    EspClearStopPolicy.Verdict.OWNER_EXTERNAL_SERIAL,
                    EspClearStopPolicy.Verdict.OWNER_EXTERNAL_BLE,
                    EspClearStopPolicy.Verdict.INVALID_REPLY ->
                        return@withTimeoutOrNull reply.result ?: "INVALID_REPLY"
                }
            }
            @Suppress("UNREACHABLE_CODE")
            "SESSION_FAILED"
        }
        return outcome ?: finalizeClearStopFailure("TIMEOUT", initialSeq)
    }

    /**
     * A failed exchange still has to read the board once before it reports a verdict: a serial
     * console (or another transport) may have cleared it, or a newer E-stop may own the latch.
     */
    private suspend fun finalizeClearStopFailure(fallback: String, initialSeq: Long?): String {
        val status = readStatusProbe() ?: return fallback
        val estop = status.optJSONObject("estop") ?: return fallback
        val verdict = EspClearStopPolicy.readbackVerdict(
            latched = if (estop.has("latched")) estop.optBoolean("latched") else null,
            seq = if (estop.has("seq")) estop.optLong("seq") else null,
            initialSeq = initialSeq,
        )
        return when (verdict) {
            EspClearStopPolicy.Verdict.CLEARED_EXTERNALLY -> "CLEARED_EXTERNALLY"
            EspClearStopPolicy.Verdict.CANCELLED_NEW_LATCH -> "CANCELLED_NEW_LATCH"
            else -> fallback
        }
    }

    private fun publishClearStopResult(token: String, guard: Long) {
        // A STOP/ESTOP that arrived while the transaction ran already published its own verdict;
        // it must not be overwritten by this now-stale one.
        if (guard != clearStopGuardStopGen) return
        val cleared = token == "STOPCLEARED" || token == "NO_LATCH" || token == "CLEARED_EXTERNALLY"
        mutable.update { it.copy(
            estopClearResult = token,
            estopLatched = when {
                cleared -> false
                token == "CANCELLED_NEW_LATCH" -> true
                else -> it.estopLatched
            },
            estopLatchReason = if (cleared) "NONE" else it.estopLatchReason,
            estopReason = if (cleared) "NONE" else it.estopReason) }
        android.util.Log.i("MiBotEspCommand",
            "CLEARSTOP_RESULT token=$token cleared=$cleared session=$session epoch=$epoch")
    }

    /** A fresh, read-only `/api/status`; it never moves a wheel and never retries by itself. */
    private suspend fun readStatusProbe(): JSONObject? {
        val address = endpoint
        if (address.isBlank() || mutable.value.connection != "CONNECTED") return null
        return withContext(Dispatchers.IO) {
            try {
                val call = http.newCall(Request.Builder().url("$address/api/status")
                    .header("Cache-Control", "no-store").build())
                call.timeout().timeout(EspClearStopPolicy.STATUS_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                call.execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null || body.contentLength() > 8192) null
                    else body.string().takeIf { it.length in 1..8192 }?.let { JSONObject(it) }
                        ?.takeIf { it.optString("protocol") == "ESP-COMM/1.1" }
                }
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        }
    }

    /**
     * WO-Q3: one immediate, read-only `/api/status` after an accepted HTTP STOP, so the App's stop
     * handshake can observe the STOP's own `stopCounter` instead of waiting up to a full telemetry
     * cycle. It publishes the frame through the existing [updateStatus] path and never sends a
     * control frame, acquires ownership, retries or invents a counter.
     *
     * @return true when a valid frame was applied to the state.
     */
    internal suspend fun refreshStatusAfterStop(): Boolean {
        val status = readStatusProbe() ?: return false
        return try {
            updateStatus(status, SystemClock.elapsedRealtime())
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    /** `SESSION_RENEW` is the existing nonce rebuild; waiting for its SESSION reply stays bounded. */
    private suspend fun renewSessionForClearStop(): Boolean {
        if (sessionRefreshPending) return false
        val waiter = CompletableDeferred<Long?>()
        sessionRenewWaiter = waiter
        sessionRefreshPending = control?.send("SESSION_RENEW") == true
        if (!sessionRefreshPending) { sessionRenewWaiter = null; return false }
        val issued = withTimeoutOrNull(1_500L) { waiter.await() }
        if (sessionRenewWaiter === waiter) sessionRenewWaiter = null
        if (issued == null || issued <= 0L) return false
        lastHeartbeatAckAtMs = 0L
        return true
    }

    /**
     * One step of the transaction. The reply is matched by session/epoch/sequence, so a late answer
     * to a previous step can never be used as the verdict of this one.
     */
    private suspend fun sendClearStep(
        command: String,
        build: (session: Long, epoch: Long, sequence: Long) -> EspLinkProtocol.Build,
    ): EspBleProtocol.CommandReply? {
        val sid = session
        if (sid == 0L || mutable.value.connection != "CONNECTED") return null
        val frameEpoch = maxOf(epoch, mutable.value.espEpoch, 1L)
        if (seq >= Int.MAX_VALUE.toLong() - 1L) return null
        val number = allocateSequence()
        val built = build(sid, frameEpoch, number) as? EspLinkProtocol.Build.Ok ?: return null
        val tail = built.text.removePrefix("W1 $sid $frameEpoch $number ")
        val waiter = CompletableDeferred<EspBleProtocol.CommandReply?>()
        clearStepAck = ClearStepAck(sid, frameEpoch, number, waiter)
        android.util.Log.i("MiBotEspCommand",
            "CLEARSTOP_${command}_TX session=$sid epoch=$frameEpoch seq=$number")
        val sent = sendDeclared(number, tail, frameEpoch)
        if (sent == 0L) {
            if (clearStepAck?.sequence == number) clearStepAck = null
            return null
        }
        val reply = withTimeoutOrNull(EspClearStopPolicy.STEP_ACK_TIMEOUT_MS) { waiter.await() }
        if (clearStepAck?.sequence == number) clearStepAck = null
        if (reply != null && reply.ok) epoch = maxOf(epoch, reply.epoch)
        return reply
    }
    /**
     * A STOP delivered over the plain HTTP route, bypassing the W1 control session.
     *
     * This is the Wi-Fi stop channel the App's automatic boot/reconnect stop handshake uses: the
     * socket session may exist while the firmware's motion session is empty, so a W1 STOP would be
     * answered from a state the handshake is trying to prove. `/api/stop` is accepted without that
     * session and answers `HTTP_ACK_STOP`. It never latches the e-stop and never sends ESTOP.
     *
     * `internal`: the App's stop handshake is the only caller outside this client. A UI or skill path
     * must not post a stop directly.
     */
    internal fun requestHttpStop(
        callerTag: StopCallerTag,
        command: String = "STOP",
        requestGeneration: Long = stopFence.current(),
        detail: String? = null,
    ) {
        stopOwedCallerTag = callerTag
        traceStop("WIFI_HTTP", command, callerTag, detail)
        if (!endpointRoutedLocally(endpoint)) {
            mutable.update { it.copy(stopAck = "LINK_UNAVAILABLE") }
            return
        }
        val address = endpoint
        val token = secret
        if (address.isBlank() || token.isBlank()) { mutable.value = mutable.value.copy(stopAck = "NO_CONTROL_SESSION"); return }
        stopFence.requestStop(requestGeneration)
        stopOwedCommand = command
        mutable.value = mutable.value.copy(stopAck = "SENT_NOT_ACKNOWLEDGED", stopGeneration = requestGeneration,
            stopAckGeneration = 0, stopOwed = true)
        val path = if (command == "ESTOP") "/api/estop" else "/api/stop"
        scope.launch(Dispatchers.IO) {
            val result = try {
                val req = Request.Builder().url("$address$path").header("Authorization", "Bearer $token")
                    .post(ByteArray(0).toRequestBody()).build()
                http.newCall(req).execute().use { if (it.isSuccessful) "HTTP_ACK_STOP" else "HTTP_${it.code}" }
            } catch (_: Exception) { "SEND_FAILED" }
            // An HTTP reply that belongs to a replaced session is evidence for that old session only;
            // applying it here would paint a fresh link with a STOP it never received.
            if (requestGeneration != stopFence.current()) return@launch
            val accepted = result == "HTTP_ACK_STOP"
            if (accepted) stopFence.confirmStop(requestGeneration)
            mutable.value = mutable.value.copy(
                stopAck = result,
                stopAckGeneration = if (accepted) requestGeneration else 0,
                stopOwed = stopFence.owesStop(),
                estopLatched = if (accepted && command == "ESTOP") true else mutable.value.estopLatched,
                estopLatchReason = if (accepted && command == "ESTOP") "ESTOP" else mutable.value.estopLatchReason)
        }
    }
    /** Explicit human ARM only. Independent from Brain/Skills autonomous execution. */
    private fun stoppedOwnership(s: EspWifiState) = s.stopAck == "ESP_ACK_STOP" &&
        s.session == session && session != 0L && s.owner == "WIFI" && s.ownerSession == session && !s.armed &&
        s.pwm == listOf(0, 0, 0, 0) && s.receivedAt > 0 && SystemClock.elapsedRealtime() - s.receivedAt in 0..500

    /**
     * Explicit human ARM only. Independent from Brain/Skills autonomous execution.
     *
     * `internal`: the unified motion gateway ([DualLinkController]) is the only caller; a UI or
     * skill path must not arm a transport directly.
     */
    internal fun arm() {
        val s = mutable.value
        if (s.firmware == MANUAL_PI_FIRMWARE && !s.manualPwmMode && !piReady(s)) {
            mutable.update { it.copy(error = "PI_SPEED_UNAVAILABLE") }; return
        }
        // Only a new explicit ARM may reuse ownership proven by this session's STOP ACK.
        val stoppedOwner = stoppedOwnership(s)
        if (s.connection != "CONNECTED" || (!s.motionOwned && !stoppedOwner) || s.ownerSession != s.session || !s.enabled || s.fault || s.owner != "WIFI" ||
            SystemClock.elapsedRealtime() - s.receivedAt > 500) return
        val now = SystemClock.elapsedRealtime()
        if (armSequence != 0L && now - armPendingAt <= EspLinkPolicy.DIAGNOSTIC_ACK_MS) return
        if (stoppedOwner) mutable.update { it.copy(motionOwned = true) }
        armPendingAt = now
        armSequence = send("ARM")
    }
    private fun drive(left: Int, right: Int): Long {
        val s = mutable.value
        // The 120-step legacy scale belongs only to the closed-loop counts/s adapter.
        // Raw manual DRIVE uses the ESP-advertised 8-bit PWM ceiling on every link.
        val limit = if (s.firmware == MANUAL_PI_FIRMWARE && !s.manualPwmMode) 120 else s.manualPwmCeiling
        if (!motionReady(s) ||
            left !in -limit..limit || right !in -limit..limit) { stop(); return 0 }
        val pi = s.firmware == MANUAL_PI_FIRMWARE && !s.manualPwmMode
        if (pi && !piReady(s)) {
            stop(); mutable.update { it.copy(error = "PI_SPEED_UNAVAILABLE") }; return 0
        }
        if (pi && listOf(left, right).any { it != 0 && it in -66..66 }) {
            stop(); mutable.update { it.copy(error = "PI_TARGET_UNQUALIFIED") }; return 0
        }
        // Use the least-delayed sample, not the latest packet's variable Wi-Fi delay.
        // ESP caps the expiry and each manual lease at 250ms. Use the full permitted
        // lease to tolerate Wi-Fi jitter at the lower, sustainable request cadence.
        val expiry = (SystemClock.elapsedRealtime() + clockOffset + 250) and 0xffffffffL
        pendingMotionCommand = if (pi) "SPEED" else "DRIVE"
        // This exact field candidate alone maps the existing 120-step pad to bounded counts/s.
        return if (pi) send("SPEED ${left * 15} ${right * 15} 250 $expiry")
            else send("DRIVE $left $right 250 $expiry")
    }
    private fun piReady(s: EspWifiState) = s.speedAvailable && s.speedHealthy == 15
    internal fun setManualPwmMode(raw: Boolean) {
        if (raw == mutable.value.manualPwmMode) return
        if (permit || motion?.isActive == true || armSequence != 0L || mutable.value.armed) stop()
        mutable.update { it.copy(manualPwmMode = raw) }
    }

    /**
     * Switch the degraded-driving mask (`WHEELMASK`), the only wheel-disable authority there is.
     *
     * The firmware refuses the command while its outputs are live, so the current manual lease is
     * withdrawn through the existing [releaseHold] path first (`DRIVE 0 0`, which clears the lease
     * without revoking ARM/ownership). The ESP remains the authority: its ACK, not this call, says
     * whether the mask was accepted, and `ALL` is refused locally because the App never offers it.
     */
    fun setWheelMode(mask: Int): Boolean {
        val s = mutable.value
        val value = DegradedWheels.sanitize(mask)
        if (value == DegradedWheels.MASK_ALL) {
            mutable.update { it.copy(error = "WHEELMASK_ALL_REFUSED") }; return false
        }
        if (s.connection != "CONNECTED" || session <= 0) {
            mutable.update { it.copy(error = "WHEELMASK_OFFLINE") }; return false
        }
        releaseHold()
        val number = send("WHEELMASK " + DegradedWheels.commandToken(value))
        if (number == 0L) { mutable.update { it.copy(error = "WHEELMASK_SEND_FAILED") }; return false }
        wheelMaskSequence = number
        pendingWheelMask = value
        mutable.update { it.copy(wheelModeResult = "SENT_NOT_ACKNOWLEDGED") }
        return true
    }

    /** Manually clear latched wheel speed-loop fault and autoSuspect warning on ESP. */
    suspend fun clearWheelFault(): Result<String> = withContext(Dispatchers.IO) {
        val address = endpoint
        val authToken = secret
        if (address.isBlank() || mutable.value.connection != "CONNECTED") {
            return@withContext Result.failure(IllegalStateException("Wi-Fi 未连接 ESP"))
        }
        if (authToken.isBlank()) {
            return@withContext Result.failure(IllegalStateException("缺少 ESP 控制令牌"))
        }
        runCatching {
            val req = Request.Builder()
                .url("$address/api/wheel/clear-fault")
                .header("Authorization", "Bearer $authToken")
                .post(ByteArray(0).toRequestBody())
                .build()
            http.newCall(req).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}: ${bodyText.take(120)}")
                }
                readStatusProbe()?.let { statusJson ->
                    runCatching { updateStatus(statusJson, SystemClock.elapsedRealtime()) }
                }
                "已解除轮速异常报警"
            }
        }
    }
    private fun motionReady(s: EspWifiState) = permit && s.motionPermit && s.connection == "CONNECTED" &&
        s.motionOwned && s.session == session && s.ownerSession == session && s.enabled && s.armed && !s.fault &&
        s.owner == "WIFI" && s.receivedAt > 0 && SystemClock.elapsedRealtime() - s.receivedAt in 0..500
    /**
     * Start, or keep, the renewal loop for [left]/[right].
     *
     * `internal`: only [DualLinkController] may drive. This method is a raw physical motion entry
     * and deliberately not part of the UI/skill surface.
     *
     * A repeated call with the same target is deliberately a no-op: the coordinator evaluates every
     * tick, and cancelling and relaunching the loop on each one interrupted the renewal cadence it was
     * supposed to maintain. A *different* target does replace the loop, so a changed intent is never
     * served by the old one.
     */
    internal fun hold(left: Int, right: Int) {
        if (motion?.isActive == true && holdTarget == (left to right)) return
        motion?.cancel(); motion = null; holdTarget = null; pendingMotion = 0; motionPending.clear()
        if (!permit) return
        holdTarget = left to right
        motion = scope.launch {
            var nextSendAt = 0L
            while (isActive && permit) {
                val now = SystemClock.elapsedRealtime()
                if (motionPending.values.any { now - it.at > 250 }) { stop(); return@launch }
                if (now >= nextSendAt) {
                    if (motionPending.size >= 4) { stop(); return@launch }
                    val number = drive(left, right)
                    if (number == 0L) break
                    pendingMotion = number
                    motionPending[number] = PendingRead(number, epoch, now)
                    // Each DRIVE is answered with a full status frame, unlike the
                    // firmware's no-ACK RENEWHOLD/RENEWCOUNTS verbs. Sending every
                    // 60ms overwhelmed the ESP TX path and closed the control socket.
                    // ~6/s keeps a bounded margin below the measured 6.7-8/s ceiling
                    // while the 250ms lease still expires promptly if this link stalls.
                    nextSendAt = now + 165
                }
                delay(10)
            }
        }
    }
    /** Neutralize the current lease. `internal`: gateway/safety paths only, never UI code. */
    internal fun releaseHold() {
        val wasLive = permit || motion?.isActive == true || pendingMotion != 0L || armSequence != 0L
        motion?.cancel(); motion = null; holdTarget = null; pendingMotion = 0; motionPending.clear()
        if (permit && mutable.value.firmware != MANUAL_PI_FIRMWARE) drive(0, 0) else if (wasLive) stop()
    }
    /** Explicit diagnostic fault injection: verifies remote watchdog without sending STOP. */
    fun interruptConnectionForDiagnostics() { failed(generation, "DIAGNOSTIC_LINK_INTERRUPTION") }
    /** Keep transport/heartbeat alive, but send neither renewed motion nor STOP/neutral. */
    internal fun pauseMotionRenewalForDiagnostics() { motion?.cancel(); motion = null; holdTarget = null; pendingMotion = 0; motionPending.clear() }

    /**
     * Give up the **motion session** while keeping the link itself alive.
     *
     * The dual-link design keeps both transports online: only the motion owner is exclusive on the
     * ESP. Handing the control channel to BLE therefore must not tear the Wi-Fi socket down, because
     * that would also stop Wi-Fi telemetry, RTT samples and diagnostics on a link that is still
     * perfectly healthy. The auto-connect preference is deliberately untouched here — a separate
     * removal step is the only thing allowed to clear it.
     */
    fun releaseControlSession() {
        motion?.cancel(); motion = null; pendingMotion = 0; motionPending.clear()
        permit = false; armSequence = 0
        if (session != 0L) { stop(); send("RELEASE") }
    }

    /**
     * Explicit hand-over of the motion session to Wi-Fi.
     *
     * The dual-link design keeps the socket, heartbeat, telemetry and the auto-connect preference
     * exactly as they are; only motion ownership moves. The ESP refuses the hand-over while the
     * incumbent still holds a live lease (`OWNER_ACTIVE`) and when the stated epoch would regress
     * (`STALE`), so a refused attempt cannot disturb a running press and is safe to retry.
     */
    internal fun takeoverSession(): Boolean {
        if (session == 0L) return false
        val now = SystemClock.elapsedRealtime()
        if (sessionRefreshPending || takeoverSequence != 0L && now - takeoverPendingAt <= EspLinkPolicy.DIAGNOSTIC_ACK_MS) return false
        takeoverPendingAt = now
        val number = sendAt("TAKEOVER", EspLinkProtocol.takeoverEpoch(mutable.value.espEpoch, epoch))
        if (number == 0L) return false
        takeoverSequence = number
        return true
    }

    /** Caller supplies only its own BLE session after matching the authenticated ESP boot. Never ARM. */
    internal fun canAcquireStoppedPiControl(ownBleSession: Long? = null): Boolean {
        val s = mutable.value
        return s.firmware == MANUAL_PI_FIRMWARE && s.connection == "CONNECTED" && s.session > 0 &&
            s.enabled && !s.fault && !s.armed && !s.motionPermit && s.pwm == listOf(0, 0, 0, 0) &&
            s.receivedAt > 0 && SystemClock.elapsedRealtime() - s.receivedAt in 0..500 &&
            (s.owner == "NONE" || s.owner == "BLE" && ownBleSession != null && ownBleSession > 0 && s.ownerSession == ownBleSession)
    }

    internal fun acquireStoppedPiControl(ownBleSession: Long? = null): Boolean =
        canAcquireStoppedPiControl(ownBleSession) && takeoverSession()

    /** Closed-loop target on the Wi-Fi link; the ESP reports whether the hardware is qualified. */
    internal fun speed(leftCps: Int, rightCps: Int): Boolean {
        val s = mutable.value
        if (!motionReady(s) || s.firmware == MANUAL_PI_FIRMWARE && !piReady(s)) return false
        // Allocate once: building with `seq + 1` and then letting send() allocate again could
        // hand the frame a different number than the one stripped from its text.
        val number = allocateSequence()
        val text = when (val built = EspLinkProtocol.speed(session, epoch, number, leftCps, rightCps, 200,
            (SystemClock.elapsedRealtime() + clockOffset + 250) and 0xffffffffL,
            speedLimit = if (s.firmware == MANUAL_PI_FIRMWARE) 1800 else 5000)) {
            is EspLinkProtocol.Build.Refused -> return false
            is EspLinkProtocol.Build.Ok -> built.text.removePrefix("W1 $session $epoch $number ")
        }
        val sent = sendDeclared(number, text)
        if (sent == 0L) return false
        speedSequence = sent
        return true
    }

    /** Send with the epoch the hand-over requires, without disturbing the tracked epoch. */
    private fun sendAt(command: String, handoverEpoch: Long): Long {
        if (session == 0L) return 0
        // Every control frame, including this one, comes from the one serialized allocator:
        // a bare `++seq` could duplicate or reorder a number the firmware answers with STALE.
        val number = allocateSequence()
        android.util.Log.i("MiBotEspCommand", "TX epoch=$handoverEpoch seq=$number $command")
        val sent = sendDeclared(number, command, handoverEpoch)
        if (sent != 0L && handoverEpoch > epoch) epoch = handoverEpoch
        return sent
    }
    /**
     * Drop the gate snapshot with the link it came from.
     *
     * Keeping it across a disconnect would show a stored calibration (and a switch position) that this
     * link can no longer vouch for; the page must fall back to "not read" instead.
     */
    private fun forgetGateState() {
        gate.value = null
        gateSequence = 0
        calibrationSequence = 0
        pendingCalibrationAck?.let {
            pendingCalibrationAck = null
            it.deferred.complete(EspCalibrationOutcome(false, "DISCONNECTED"))
        }
        calibrationFeedback.value = ""
    }

    private fun failed(gen: Int, reason: String) {
        if (gen != generation) return
        val previousState = mutable.value
        android.util.Log.w("MiBotEspCommand",
            "ESP_CTRL_RECONNECT reason=$reason was=${previousState.connection} " +
                "socket=${previousState.socketFailure} retry=${recoveryAttempt + 1} " +
                "boot=${previousState.boot} controlAckAgeMs=${SystemClock.elapsedRealtime() - previousState.controlAckAtMs} " +
                "routedNetwork=${routeNetwork != null} hotspot=${localHotspotSubnet?.gateway ?: "none"}")
        clearRobotState()
        val stopPending = pendingStop != null
        // B4b-11: a link that goes away while this session had live work owes a STOP. The flag
        // survives the reconnect, so the first authenticated session replays it before any work.
        val hadActiveWork = stopPending || permit || pendingMotion != 0L || motion?.isActive == true ||
            mutable.value.motionOwned || synchronized(finiteGoalLock) { finiteGoalInFlight }
        stopFence.lost(hadActiveWork)
        forgetGateState()
        controlFeedbackForDiagnostics = null
        generation++; motion?.cancel(); permit = false; pendingMotion = 0; motionPending.clear(); armSequence = 0
        pendingStatus = null; pendingStop = null; sessionCall?.cancel(); sessionCall = null
        freshness?.cancel(); connectionJob?.cancel(); heartbeat?.cancel(); control?.cancel(); telemetry?.cancel(); session = 0
        val pendingCommand = if (estopSequence > 0) "ESTOP" else "STOP"
        estopSequence = 0
        if (clearStopTxActive) mutable.update { it.copy(estopClearResult = "CANCELLED_BY_LINK") }
        clearStopTxActive = false; clearStopTxJob?.cancel(); clearStopTxJob = null
        clearStepAck?.let { it.deferred.complete(null); clearStepAck = null }
        sessionRenewWaiter?.let { it.complete(null); sessionRenewWaiter = null }
        val retry = desired && autoReconnectEnabled()
        if (!retry) { desired = false; if (wifiLock.isHeld) wifiLock.release() }
        recoveryAttempt++
        // A rebooted or busy ESP answers again within a few hundred milliseconds; starting the backoff
        // at two seconds turned a brief outage into eight or ten seconds of unavailable control.
        val retryDelay = minOf(30_000L, 500L * (1L shl (recoveryAttempt - 1).coerceAtMost(6)))
        mutable.update { it.copy(connection = if (retry) "RECONNECTING" else if (reason in listOf("SESSION_HTTP_401", "SESSION_HTTP_403")) "AUTH_FAILED" else "ERROR", error = reason, receivedAt = 0, session = 0, motionPermit = false, armed = false, enabled = false,
            owner = "UNKNOWN", pwm = emptyList(), counts = emptyList(), controlAckAtMs = 0,
            linkGeneration = 0, stopGeneration = 0, stopAckGeneration = 0, stopOwed = stopFence.owesStop(),
            reconnectAttempts = recoveryAttempt, nextRetryAtMs = if (retry) SystemClock.elapsedRealtime() + retryDelay else 0,
            motionOwned = false) }
        if (reason in listOf("SESSION_HTTP_401", "SESSION_HTTP_403")) preferences.edit().putBoolean(KEY_AUTH_REJECTED, true).apply()
        reconnect?.cancel()
        if (stopPending) requestHttpStop(owedStopTag(), pendingCommand)
        if (retry) {
            // A route-bound network may reach a moved ESP at its gateway; probe that before the
            // saved (possibly stale) IP is retried again.
            discoverRouteGateway()
            reconnect = scope.launch { delay(retryDelay); if (desired) open() }
        }
    }
    fun restoreConnection() {
        if (!desired) {
            if (restoreAuthorized()) connect(savedEndpoint(), savedToken())
            discoverHotspotCandidates()
            return
        }
        when (EspWifiRouteGate.restoreAction(
            desired = desired,
            connected = mutable.value.connection == "CONNECTED",
            connectionJobActive = connectionJob?.isActive == true,
            controlOpen = control != null,
            hasRoute = hasEspRoute(),
        )) {
            EspWifiRouteGate.RestoreAction.OPEN -> open()
            EspWifiRouteGate.RestoreAction.REQUEST_ROUTE -> routeRefresh?.invoke()
            EspWifiRouteGate.RestoreAction.NONE -> Unit
        }
        discoverHotspotCandidates()
        discoverRouteGateway()
    }

    /**
     * NSD/mDNS is not dependable for a phone's own tethered AP.
     * Query /api/status without credentials within the AP's directly attached subnet,
     * then reuse the stored control token ONLY if a fresh authenticated BLE boot matches.
     */
    fun discoverHotspotCandidates() {
        val subnet = localHotspotSubnet
        val boot = trustedBleBoot?.invoke()?.takeIf { it > 0 }
        if (apScan?.isActive != true && SystemClock.elapsedRealtime() >= nextApScanAtMs) {
            android.util.Log.i("MiBotEspCommand",
                "AP_SCAN_ENTRY subnet=${subnet?.gateway ?: "none"} boot=$boot authorized=${restoreAuthorized()} conn=${mutable.value.connection}")
        }
        if (subnet == null) return
        if (boot == null) return
        if (!restoreAuthorized() || mutable.value.connection == "CONNECTED" || apScan?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextApScanAtMs) return
        nextApScanAtMs = now + 30_000L
        val candidates = subnet.candidateAddresses()
        if (candidates.isEmpty()) return
        val expectedDiscovery = discoveryGeneration
        apScan = scope.launch(Dispatchers.IO) {
            val limit = Semaphore(12)
            val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
            try {
                coroutineScope {
                    candidates.map { ip ->
                        async {
                            limit.withPermit {
                                if (found.get() != null || !isActive || localHotspotSubnet != subnet) return@withPermit
                                val endpoint = "http://$ip"
                                val confirmed = runCatching {
                                    val request = Request.Builder().url("$endpoint/api/status")
                                        .header("Cache-Control", "no-store").build()
                                    http.newCall(request).apply {
                                        timeout().timeout(700, TimeUnit.MILLISECONDS)
                                    }.execute().use { response ->
                                        if (response.code != 200 || response.body == null ||
                                            response.body!!.contentLength() > 8192L) false
                                        else JSONObject(response.body!!.string()).let { status ->
                                            status.optString("protocol") == "ESP-COMM/1.1" &&
                                                status.optLong("boot") == boot
                                        }
                                    }
                                }.getOrDefault(false)
                                if (confirmed) found.compareAndSet(null, ip)
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                val ip = found.get()
                if (ip != null && isActive) scope.launch(Dispatchers.Main.immediate) {
                    if (expectedDiscovery == discoveryGeneration &&
                        localHotspotSubnet == subnet && trustedBleBoot?.invoke() == boot &&
                        restoreAuthorized() && mutable.value.connection != "CONNECTED") {
                        android.util.Log.i("MiBotEspCommand", "BLE_VERIFIED_AP_RECOVERY ip=$ip")
                        connect(ip, savedToken())
                    }
                }
            }
        }
    }
    /**
     * Probe the selected Wi-Fi Network's gateway when the saved ESP address is stale.
     *
     * On an ESP-hosted SoftAP the ESP is the gateway itself, so this is the cheapest route to a
     * moved board. The probe is read-only `/api/status` over the client bound to [routeNetwork], and
     * the saved token is reused only after the firmware boot matches the authenticated BLE boot.
     */
    private fun discoverRouteGateway() {
        // Requirement: the probe must ride the Network-bound client, never the VPN default route.
        if (!routeHttpBound) return
        val network = routeNetwork ?: return
        val gateway = routeGatewayIp ?: return
        val boot = trustedBleBoot?.invoke()?.takeIf { it > 0 } ?: return
        if (!restoreAuthorized() || mutable.value.connection == "CONNECTED" || gatewayProbe?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextGatewayProbeAtMs) return
        nextGatewayProbeAtMs = now + 30_000L
        val revision = routeGatewayGeneration
        val previousEndpoint = endpoint
        gatewayProbe = scope.launch(Dispatchers.IO) {
            val confirmed = runCatching {
                val request = Request.Builder().url("http://$gateway/api/status")
                    .header("Cache-Control", "no-store").build()
                http.newCall(request).apply { timeout().timeout(1_500, TimeUnit.MILLISECONDS) }
                    .execute().use { response ->
                        val body = response.body
                        if (!response.isSuccessful || body == null || body.contentLength() > 8192L) false
                        else JSONObject(body.string()).let { status ->
                            status.optString("protocol") == "ESP-COMM/1.1" && status.optLong("boot") == boot
                        }
                    }
            }.getOrDefault(false)
            if (!confirmed || !isActive) return@launch
            val candidateEndpoint = EspLocalEndpoint.parse(gateway, savedToken()) ?: return@launch
            withContext(Dispatchers.Main.immediate) {
                if (candidateEndpoint == previousEndpoint || endpoint != previousEndpoint) return@withContext
                if (revision == routeGatewayGeneration && routeNetwork == network &&
                    routeGatewayIp == gateway && trustedBleBoot?.invoke() == boot &&
                    restoreAuthorized() && mutable.value.connection != "CONNECTED") {
                    android.util.Log.i("MiBotEspCommand", "BLE_VERIFIED_ROUTE_GATEWAY_RECOVERY ip=$gateway")
                    connect(gateway, savedToken())
                }
            }
        }
    }

    /** UI-initiated retry also works while the previous address is stuck RECONNECTING. */
    fun retrySavedConnection() {
        val token = savedToken()
        if (token.isBlank()) {
            mutable.update { it.copy(error = "NO_SAVED_ESP_TOKEN") }
            return
        }
        connect(savedEndpoint(), token)
    }
    // B3 (ruling #549): a plain disconnect ends the session, it does not revoke the operator's
    // standing authorisation. Only forgetConnection() clears autoConnect/token/endpoint.
    fun disconnect(preservePreference: Boolean = true) {
        clearRobotState()
        forgetGateState()
        controlFeedbackForDiagnostics = null
        val stopPending = pendingStop != null
        val pendingCommand = if (estopSequence > 0) "ESTOP" else "STOP"
        if (!preservePreference) preferences.edit().putBoolean("autoConnect", false).apply()
        desired = false; reconnect?.cancel(); connectionJob?.cancel(); heartbeat?.cancel(); freshness?.cancel()
        pendingStatus = null; pendingStop = null; sessionCall?.cancel(); sessionCall = null
        val manualLive = permit || motion?.isActive == true || pendingMotion != 0L || armSequence != 0L
        motion?.cancel(); motion = null; permit = false; pendingMotion = 0; motionPending.clear(); armSequence = 0
        if (session != 0L && mutable.value.motionOwned) {
            if (manualLive) stop()
            send("RELEASE")
        }
        val hadActiveWork = manualLive || mutable.value.motionOwned ||
            synchronized(finiteGoalLock) { finiteGoalInFlight }
        stopFence.lost(hadActiveWork)
        generation++; control?.close(1000, "disconnect"); telemetry?.close(1000, "disconnect")
        control = null; telemetry = null; session = 0
        if (wifiLock.isHeld) wifiLock.release()
        mutable.update { it.copy(connection = "DISCONNECTED", receivedAt = 0, session = 0, motionPermit = false,
            armed = false, enabled = false, owner = "UNKNOWN", pwm = emptyList(), counts = emptyList(),
            controlAckAtMs = 0, nextRetryAtMs = 0, motionOwned = false, ownerSession = 0, stopCounter = null,
            linkGeneration = 0, stopGeneration = 0, stopAckGeneration = 0, stopOwed = stopFence.owesStop(),
            statusResult = if (mutable.value.statusResult == "PENDING") "CANCELLED" else mutable.value.statusResult) }
        if (stopPending) requestHttpStop(owedStopTag(), pendingCommand)
    }
    fun close() {
        val state = mutable.value
        val connected = state.connection == "CONNECTED" && session != 0L
        // A finite MOVE/ROT/ARC/TASK keeps running on the ESP after this client drops its socket. The
        // teardown therefore keeps the sockets open for one bounded STOP write (plus the acknowledgement
        // that proves it left) instead of disconnecting immediately.
        if (!connected || (!LinkCloseStopPolicy.wifiSendStop(true, true, state.stopAck, state.estopLatched) &&
                !LinkCloseStopPolicy.wifiWaitForFlush(true, true, state.stopAck))) {
            finishClose()
            return
        }
        // Its own scope, for the same reason as the BLE close: onCleared cancels viewModelScope right
        // after this call, and a flush queued there would be cancelled before reaching the socket.
        val teardown = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        teardown.launch {
            runCatching { withTimeoutOrNull(CLOSE_STOP_FLUSH_MS) { flushStopBeforeClose(teardown) } }
            finishClose()
        }
    }

    /** One bounded STOP flush before the sockets are closed. */
    private suspend fun flushStopBeforeClose(teardown: CoroutineScope) {
        val latest = mutable.value
        if (latest.connection != "CONNECTED" || session == 0L) return
        if (LinkCloseStopPolicy.wifiSendStop(true, true, latest.stopAck, latest.estopLatched)) {
            stop(StopCallerTag.APP_LIFECYCLE_PAUSE, "CLOSE_FLUSH")
        }
        val startedAt = SystemClock.elapsedRealtime()
        // First give the control socket a chance to acknowledge the frame it already received.
        while (SystemClock.elapsedRealtime() < startedAt + CLOSE_STOP_WS_MS &&
            LinkCloseStopPolicy.wifiStopUnconfirmed(mutable.value.stopAck)) {
            delay(10)
        }
        // The socket stayed silent: use the local HTTP endpoint before the client is shut down. The
        // ViewModel scope is already cancelled at this point, so this must run on the teardown scope.
        // The link may already have been declared dead, but HTTP does not need the WebSocket session.
        if (LinkCloseStopPolicy.wifiStopUnconfirmed(mutable.value.stopAck)) {
            requestHttpStop(owedStopTag(StopCallerTag.APP_LIFECYCLE_PAUSE), "STOP")
            while (SystemClock.elapsedRealtime() < startedAt + CLOSE_STOP_FLUSH_MS &&
                LinkCloseStopPolicy.wifiStopUnconfirmed(mutable.value.stopAck)) {
                delay(10)
            }
        }
    }

    private fun finishClose() {
        disconnect(true); stopDiscovery(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
    }

    companion object {
        private const val KEY_AUTH_REJECTED = "authRejected"
        private const val MAX_ROBOT_STATE_BYTES = 64 * 1024
        /** Bounded teardown window for a STOP that may still be on the wire. */
        private const val CLOSE_STOP_FLUSH_MS = 800L
        /** First part of that budget: wait for the control socket to confirm its own STOP. */
        private const val CLOSE_STOP_WS_MS = 500L
        const val MANUAL_PI_FIRMWARE = "comm-1.1-62cd07e-pi-20261016205606"
    }
}
