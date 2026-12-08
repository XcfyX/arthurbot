package dev.mibot.runtime.usb

import android.os.SystemClock
import dev.mibot.core.link.EspLinkProtocol
import dev.mibot.core.link.MotionIntent
import dev.mibot.core.usb.DiagnosticLink
import dev.mibot.runtime.esp.EspNavigationClock
import dev.mibot.runtime.esp.EspNavigationReading
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.random.Random

data class UsbEspState(
    val connection: String = "DISCONNECTED",
    val status: JSONObject? = null,
    val boot: Long = 0,
    val receivedAtMs: Long = 0,
    val espAtMs: Long = 0,
    val espClockBaseAtMs: Long = 0,
    val lastControlAckAtMs: Long = 0,
    val epoch: Long = 1,
    val owner: String = "UNKNOWN",
    val ownerSession: Long = 0,
    val stopCounter: Long? = null,
    val enabled: Boolean = false,
    val fault: Boolean = true,
    val armed: Boolean = false,
    val stopAck: Boolean = true,
    val error: String = "",
    val power: JSONObject? = null,
    val odometry: JSONObject? = null,
    val imu: JSONObject? = null,
    val sensorReceivedAtMs: Long = 0,
    val trajectory: List<JSONObject> = emptyList(),
    val trajectoryOriginId: Long = 0,
    val trajectoryHasMore: Boolean = false,
)

/** The CH343P is the single real USB motor link; all motions still execute on ESP. */
class UsbEspClient(
    private val link: DiagnosticLink,
    private val scope: CoroutineScope,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    /** WP-C2 attribution sink; serial bench STOPs are attributed too. */
    private val stopTrace: dev.mibot.runtime.esp.StopAttributionSink =
        dev.mibot.runtime.esp.NoopStopAttributionSink,
) {
    private val mutable = MutableStateFlow(UsbEspState())
    val state = mutable.asStateFlow()
    private var polling: Job? = null
    private var manual: Job? = null
    @Volatile private var target: MotionIntent? = null
    private var generation = 0
    private var session = 0L
    private var sequence = 0L
    private var epoch = 1L
    private var requestId = 0
    private var trajectoryBoot = 0L
    private var trajectoryOrigin = 0L
    private var trajectoryCursor = 0L
    private val trajectoryPoints = LinkedHashMap<Long, JSONObject>()

    private fun requestNumber(): Int = synchronized(this) {
        if (requestId >= Int.MAX_VALUE - 1) requestId = 0
        ++requestId
    }

    fun start() {
        if (polling?.isActive == true) return
        polling = scope.launch {
            var misses = 0
            var sampleCycle = 0
            while (isActive) {
                // A 2 kB STATUS reply needs ~175ms on a 115200 baud UART.
                // Never let read-only polling consume a live 200ms motor lease.
                if (target != null || manual?.isActive == true) {
                    delay(100)
                    continue
                }
                link.refresh()
                if (link.state.value.device == null) {
                    if (link.state.value.portOpen) link.disconnect("USB detached")
                    session = 0
                    mutable.value = UsbEspState(error = "USB_NOT_ATTACHED")
                    delay(700)
                    continue
                }
                if (!link.state.value.portOpen && !link.connect()) {
                    mutable.value = mutable.value.copy(connection = "DISCONNECTED",
                        error = link.state.value.lastError ?: "USB_CONNECT_FAILED")
                    delay(1200)
                    continue
                }
                val requestedAtMs = now()
                val data = rpc("STATUS", 600)
                if (data != null && data.optLong("boot") > 0) {
                    misses = 0
                    val prior = mutable.value
                    val boot = data.optLong("boot")
                    if (prior.boot != 0L && prior.boot != boot) {
                        stopHold()
                        session = 0
                        clearTrajectory()
                    }
                    mutable.value = UsbEspState(
                        connection = "CONNECTED", status = data,
                        boot = boot, receivedAtMs = now(),
                        espAtMs = data.optLong("at"),
                        espClockBaseAtMs = requestedAtMs,
                        lastControlAckAtMs = if (prior.boot == boot) prior.lastControlAckAtMs else 0,
                        epoch = data.optLong("epoch", 1).coerceAtLeast(1),
                        owner = data.optString("owner", "UNKNOWN"),
                        ownerSession = data.optLong("ownerSession"),
                        stopCounter = data.optLong("stopCounter", -1).takeIf { it >= 0 },
                        enabled = data.optBoolean("enabled"), fault = data.optBoolean("fault", true),
                        armed = data.optBoolean("armed"), stopAck = prior.stopAck,
                        power = if (prior.boot == boot) prior.power else null,
                        odometry = if (prior.boot == boot) prior.odometry else null,
                        imu = if (prior.boot == boot) prior.imu else null,
                        sensorReceivedAtMs = if (prior.boot == boot) prior.sensorReceivedAtMs else 0,
                        trajectory = if (prior.boot == boot) prior.trajectory else emptyList(),
                        trajectoryOriginId = if (prior.boot == boot) prior.trajectoryOriginId else 0,
                        trajectoryHasMore = if (prior.boot == boot) prior.trajectoryHasMore else false)
                    // Sensor snapshots belong to the same ESP boot. Read less often than
                    // status, and never delay a live manual lease for nonessential UI data.
                    if (target == null && ++sampleCycle % 3 == 0) {
                        val pose = rpc("ODOM", 650)
                        val attitude = rpc("IMU", 650)
                        val battery = rpc("POWER", 650)
                        if (mutable.value.boot == boot && mutable.value.connection == "CONNECTED") {
                            fun sameBoot(payload: JSONObject?): JSONObject? =
                                payload?.takeIf { it.optLong("boot", -1) == boot }
                            mutable.value = mutable.value.copy(
                                odometry = sameBoot(pose),
                                imu = sameBoot(attitude),
                                power = sameBoot(battery),
                                sensorReceivedAtMs = now())
                        }
                        // Bounded, read-only 12-point page. Keep old values only for this boot/origin.
                        val trail = rpc("TRAJ $trajectoryCursor 12", 850)
                        if (trail?.optBoolean("ok") == true &&
                            trail.optLong("boot", -1) == mutable.value.boot && target == null)
                            acceptTrajectory(trail, boot)
                    }
                } else if (++misses >= 2) {
                    session = 0
                    mutable.value = mutable.value.copy(connection = "DISCONNECTED",
                        error = link.state.value.lastError ?: "USB_STATUS_TIMEOUT")
                }
                delay(if (target != null) 350 else 500)
            }
        }
    }

    private fun clearTrajectory() {
        trajectoryBoot = 0
        trajectoryOrigin = 0
        trajectoryCursor = 0
        trajectoryPoints.clear()
    }

    private fun acceptTrajectory(page: JSONObject, boot: Long) {
        val origin = page.optLong("originId", 0)
        if (origin <= 0) return
        if (trajectoryBoot != boot || trajectoryOrigin != origin || page.optBoolean("truncated")) {
            clearTrajectory()
            trajectoryBoot = boot
            trajectoryOrigin = origin
        }
        val points = page.optJSONArray("points") ?: return
        for (i in 0 until points.length()) {
            val point = points.optJSONObject(i) ?: continue
            val seq = point.optLong("seq", -1)
            if (seq <= 0 || !point.optDouble("xMm", Double.NaN).isFinite() ||
                !point.optDouble("yMm", Double.NaN).isFinite()) continue
            trajectoryPoints[seq] = point
            while (trajectoryPoints.size > 512)
                trajectoryPoints.remove(trajectoryPoints.keys.first())
        }
        trajectoryCursor = page.optLong("nextAfter", trajectoryCursor).coerceAtLeast(trajectoryCursor)
        mutable.value = mutable.value.copy(
            trajectory = trajectoryPoints.values.toList(),
            trajectoryOriginId = origin,
            trajectoryHasMore = page.optBoolean("hasMore"))
    }

    private suspend fun rpc(command: String, timeout: Int = 600, priority: Boolean = false): JSONObject? {
        val id = requestNumber()
        val name = command.substringBefore(' ')
        val result = link.exchangeLine("U1 " + id + " " + command,
            "U1 " + id + " " + name + " ", timeout, priority) ?: return null
        return runCatching { JSONObject(result) }.getOrNull()
    }

    private suspend fun send(build: EspLinkProtocol.Build): String? {
        val frame = (build as? EspLinkProtocol.Build.Ok)?.text ?: return null
        val fields = frame.split(' ')
        val prefix = fields.take(4).joinToString(" ") + " "
        val result = link.exchangeLine(frame, prefix, 300) ?: return null
        val reply = result.split(' ')
        if (reply.size >= 2 && reply[0] == "OK")
            mutable.value = mutable.value.copy(lastControlAckAtMs = now())
        return if (reply.size >= 2) reply[0] + "_" + reply[1] else null
    }

    private fun espClock(): Long {
        val s = state.value
        // Base at STATUS request time, not receipt time: status JSON requires
        // significant UART transmission time. Do not clamp elapsed at 2s;
        // sustained manual presses must keep absolute expiry advancing.
        val base = s.espClockBaseAtMs.takeIf { it > 0 } ?: s.receivedAtMs
        return (s.espAtMs + (now() - base).coerceAtLeast(0)) and 0xffffffffL
    }

    private suspend fun beginManual(): Boolean {
        val state = state.value
        if (state.connection != "CONNECTED" || now() - state.receivedAtMs > 1000 ||
            state.fault || !state.enabled || state.boot == 0L) return false
        session = Random.nextInt(1, Int.MAX_VALUE).toLong()
        sequence = 0
        epoch = state.epoch.coerceAtLeast(1)
        val hello = send(EspLinkProtocol.hello(session, epoch, ++sequence))
        if (hello != "OK_HELLO") {
            if (hello !in setOf("ERR_OWNER_BUSY", "ERR_OWNER_ACTIVE", "ERR_STALE")) return false
            if (send(EspLinkProtocol.takeover(session, epoch, ++sequence)) != "OK_TAKEOVER") return false
        }
        return send(EspLinkProtocol.arm(session, epoch, ++sequence)) == "OK_ARM"
    }

    fun hold(intent: MotionIntent) {
        // A new live gesture outranks a long read-only STATUS/IMU/trajectory page.
        // Invalidate the pending read so the USB mutex yields promptly for HELLO/DRIVE.
        if (target == null && manual?.isActive != true) link.interruptWire()
        target = intent
        if (manual?.isActive == true) return
        val token = ++generation
        manual = scope.launch {
            if (!beginManual()) { target = null; return@launch }
            while (isActive && token == generation) {
                val intentNow = target ?: break
                val expires = (espClock() + 200) and 0xffffffffL
                val frame = when (intentNow) {
                    is MotionIntent.Drive -> EspLinkProtocol.drive(session, epoch, ++sequence,
                        intentNow.left, intentNow.right, 200, expires)
                    is MotionIntent.SingleWheel -> EspLinkProtocol.wheel(session, epoch, ++sequence,
                        intentNow.wheel, intentNow.pwm, 200, expires)
                }
                val acknowledged = send(frame)
                val expected = if (intentNow is MotionIntent.Drive) "OK_DRIVE" else "OK_WHEEL"
                if (acknowledged != expected) {
                    if (acknowledged == null)
                        mutable.value = mutable.value.copy(connection = "DISCONNECTED", error = "USB_CONTROL_ACK_LOST")
                    break
                }
                delay(100)
            }
            target = null
        }
    }

    fun stopHold() {
        target = null
        ++generation
        manual?.cancel()
        manual = null
        session = 0
    }

    /** Not just a lease release: stops a live, self-sustaining ESP goal too. */
    fun stop(callerTag: dev.mibot.runtime.esp.StopCallerTag, detail: String? = null) {
        traceStop("STOP", callerTag, detail)
        // Invalidate the old writer before an in-flight read can enqueue a DRIVE.
        link.interruptWire(priority = true)
        stopHold()
        mutable.value = mutable.value.copy(stopAck = false)
        scope.launch {
            val response = rpc("STOP", 800, priority = true)
            mutable.value = mutable.value.copy(
                stopAck = response?.optBoolean("ok", false) == true &&
                    response.optLong("boot", -1) == mutable.value.boot)
        }
    }

    private fun traceStop(verb: String, callerTag: dev.mibot.runtime.esp.StopCallerTag, detail: String?) {
        val state = mutable.value
        stopTrace.record(
            dev.mibot.runtime.esp.StopAttribution(
                tsMs = now(),
                transport = "USB",
                verb = verb,
                callerTag = callerTag,
                stopCounterBefore = state.stopCounter,
                // The U1 `boot` field is encoderBoot, not the C1 bootId; a STATUS frame without
                // `bootId` stays null rather than persisting a mislabelled identity.
                bootId = state.status?.optLong("bootId", -1L)?.takeIf { it >= 0L },
                detail = detail,
            ),
        )
    }

    fun release(callerTag: dev.mibot.runtime.esp.StopCallerTag) {
        if (target != null || manual?.isActive == true) stop(callerTag, "RELEASE")
    }

    /**
     * E-stop latch over the USB W1 lane. [stop] keeps the ordinary STOP meaning; this is the only
     * path that latches, and it does not need a session because the firmware accepts ESTOP as a
     * stop-like frame from any transport.
     */
    fun emergencyStop(
        callerTag: dev.mibot.runtime.esp.StopCallerTag,
        detail: String = "OPERATOR",
    ) {
        traceStop("ESTOP", callerTag, detail)
        link.interruptWire(priority = true)
        stopHold()
        mutable.value = mutable.value.copy(stopAck = false)
        scope.launch {
            val ack = send(EspLinkProtocol.estop(session.takeIf { it > 0 } ?: 1L,
                epoch.coerceAtLeast(1L), ++sequence))
            mutable.value = mutable.value.copy(stopAck = ack == "OK_ESTOP",
                error = if (ack == "OK_ESTOP") "" else "ESTOP_${ack ?: "UNCONFIRMED"}")
        }
    }

    /**
     * The explicit release. The firmware accepts CLEARSTOP only from a live session, so an absent
     * one is established with HELLO first. It never ARM's and never resumes the cut motion.
     */
    fun clearEmergencyStop() {
        scope.launch {
            if (session == 0L) {
                session = Random.nextInt(1, Int.MAX_VALUE).toLong()
                sequence = 0
                epoch = state.value.epoch.coerceAtLeast(1)
                val hello = send(EspLinkProtocol.hello(session, epoch, ++sequence))
                if (hello != "OK_HELLO") {
                    mutable.value = mutable.value.copy(error = "CLEARSTOP_SESSION:${hello ?: "UNCONFIRMED"}")
                    return@launch
                }
            }
            val ack = send(EspLinkProtocol.clearStop(session, epoch, ++sequence))
            mutable.value = mutable.value.copy(error = if (ack == "OK_STOPCLEARED" || ack == "ERR_NO_LATCH") "" else "CLEARSTOP_${ack ?: "UNCONFIRMED"}")
        }
    }

    /** Reset ESP-owned odometry through the selected USB transport, never via a stale Wi-Fi IP. */
    suspend fun resetOdometryOrigin(): String {
        val previousBoot = state.value.boot
        if (state.value.connection != "CONNECTED" || previousBoot <= 0)
            return "USB_NOT_CONNECTED"
        val response = rpc("ODOMRESET", 800) ?: return "USB_ODOM_RESET_UNCONFIRMED"
        if (response.optBoolean("ok") && response.optLong("boot", -1) == previousBoot) {
            clearTrajectory()
            mutable.value = mutable.value.copy(odometry = null, sensorReceivedAtMs = 0,
                trajectory = emptyList(), trajectoryOriginId = 0, trajectoryHasMore = false)
            return "已重置 USB 里程计原点"
        }
        return response.optString("result", "USB_ODOM_RESET_REJECTED")
    }

    suspend fun readFiniteGoal(): JSONObject? = rpc("GOAL")
    suspend fun readFiniteGoalById(id: Int): JSONObject? =
        if (id > 0) rpc("RESULT " + id) else null

    suspend fun submitFiniteGoal(command: String, expectedBoot: Long? = null): EspTaskSubmission {
        val id = EspTaskSubmission.parseId(command)
        val snapshot = state.value
        fun outcome(s: EspTaskSubmissionState, reason: String) =
            EspTaskSubmission(s, id, snapshot.boot.takeIf { it > 0 }, "USB", reason)
        if (id == null || command.length > 384 || command.any { it.code !in 32..126 })
            return outcome(EspTaskSubmissionState.REJECTED, "INVALID_COMMAND")
        if (expectedBoot != null && expectedBoot != snapshot.boot)
            return outcome(EspTaskSubmissionState.UNKNOWN, "BOOT_CHANGED")
        if (snapshot.connection != "CONNECTED" || snapshot.stopCounter == null ||
            now() - snapshot.receivedAtMs > 1000)
            return outcome(EspTaskSubmissionState.UNKNOWN, "USB_STALE")
        val prior = readFiniteGoalById(id)
            ?: return outcome(EspTaskSubmissionState.UNKNOWN, "RESULT_QUERY_UNAVAILABLE")
        if (prior.optLong("boot") != snapshot.boot)
            return outcome(EspTaskSubmissionState.UNKNOWN, "BOOT_CHANGED")
        if (prior.optBoolean("found")) return outcome(EspTaskSubmissionState.ACCEPTED, "ALREADY_PRESENT")
        val result = rpc("SUBMIT " + snapshot.boot + " " + snapshot.stopCounter + " " + command, 1200)
            ?: return outcome(EspTaskSubmissionState.UNKNOWN, "USB_ACK_MISSING")
        if (result.optLong("boot") != snapshot.boot)
            return outcome(EspTaskSubmissionState.UNKNOWN, "BOOT_CHANGED")
        return outcome(if (result.optBoolean("ok")) EspTaskSubmissionState.ACCEPTED
            else EspTaskSubmissionState.REJECTED, result.optString("result", "UNKNOWN"))
    }

    suspend fun navigation(kind: String, maxAgeMs: Long = 500): EspNavigationReading? {
        if (kind != "ODOM" && kind != "IMU" || maxAgeMs !in 1..5000) return null
        val current = state.value
        if (current.connection != "CONNECTED" || now() - current.receivedAtMs > 2000) return null
        val begin = now()
        val data = rpc(kind, 700) ?: return null
        val end = now()
        if (state.value.boot != current.boot || data.optLong("boot", -1) != current.boot ||
            !data.optBoolean(if (kind == "ODOM") "valid" else "imuValid")) return null
        val at = data.optLong("at", -1)
        val sampled = data.optLong("sampledAtMs", -1)
        val age = data.optLong("ageMs", -1)
        val conservative = EspNavigationClock.conservativeAgeMs(at, sampled, age, end - begin) ?: return null
        if (conservative > maxAgeMs) return null
        val origin = if (kind == "ODOM") data.optLong("originId", -1).takeIf { it > 0 } else null
        if (kind == "ODOM" && origin == null) return null
        return EspNavigationReading(data, "USB", current.boot, sampled, at, origin, end, conservative)
    }

    fun close() {
        // A finite MOVE/ROT/ARC/TASK goal keeps running on the ESP after a local lease
        // release, so tearing the client down without a STOP would leave the car moving.
        // The port is still open here (callers close DiagnosticLink after this), so try
        // one priority STOP. The priority fence makes any in-flight poll/read yield in
        // ~20 ms and rpc() is itself bounded to 800 ms. A missing ACK or broken write
        // must never throw out of close.
        if (link.state.value.portOpen) {
            traceStop("STOP", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE, "USB_CLOSE")
            runCatching { runBlocking { rpc("STOP", 800, priority = true) } }
        }
        stopHold()
        polling?.cancel()
        polling = null
    }
}
