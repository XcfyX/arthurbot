package dev.mibot.runtime.esp

import android.os.SystemClock
import dev.mibot.core.events.EventJournal
import dev.mibot.core.link.ControlAction
import dev.mibot.core.link.DualLinkCoordinator
import dev.mibot.core.link.DualLinkManager
import dev.mibot.core.link.EspOwnership
import dev.mibot.core.link.HandoffState
import dev.mibot.core.link.LinkId
import dev.mibot.core.link.LinkObservation
import dev.mibot.core.link.LinkPreference
import dev.mibot.core.link.LinkSnapshot
import dev.mibot.core.link.MotionIntent
import dev.mibot.core.link.MotionHandoff
import dev.mibot.core.link.StopCounterAggregator
import dev.mibot.core.link.TaskLinkChoice
import dev.mibot.core.link.chooseAutoTaskLink
import dev.mibot.runtime.esp.ble.EspBleClient
import dev.mibot.runtime.usb.UsbEspClient
import dev.mibot.runtime.esp.ble.EspBleNavigationSample
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owner id for a press started by the on-device operator surfaces. Every other caller (a remote
 * console, a test double, a future automation entry) must pass its own distinct id so that press
 * ownership stays meaningful. See [DualLinkController.beginHold].
 */
const val LOCAL_OWNER = PressOwnership.LOCAL

/**
 * Owner id for a press started by a remote console over the N1 host service.
 *
 * This constant exists so that the owner value has exactly one source: a remote caller must pass it to
 * both [DualLinkController.beginHold] and [DualLinkController.endHold]. Passing it to only one of the
 * two is a real hazard — see the warning on [DualLinkController.endHold].
 */
const val REMOTE_OWNER = PressOwnership.REMOTE

/**
 * AUTO_BLE keeps both transports connected and lets the dual-link scorer pick the motion channel
 * (a healthy Wi-Fi link normally wins, BLE takes over the moment Wi-Fi degrades). Strict modes pin
 * motion to a single ESP transport.
 */
enum class EspControlMode { USB_ONLY, AUTO_BLE, BLE_ONLY, WIFI_ONLY }

/**
 * Binds the pure dual-link decision to the two real transports.
 *
 * [DualLinkCoordinator] decides *what* should happen; this class is the only place that knows *how*:
 * which client's renewal loop is running, when to ARM the new owner of a hand-over, and how often a
 * refused `TAKEOVER` may be retried. Safety is never decided here — the ESP's lease, watchdog, ARM
 * gate and ownership rules remain the authority, and this layer only reports what it observes.
 *
 * Both links stay connected and keep reporting state on every tick regardless of which one carries
 * motion, which is the point of a parallel link rather than a failover pair.
 */
class DualLinkController(
    private val scope: CoroutineScope,
    private val wifi: EspWifiClient,
    private val ble: EspBleClient,
    private val usb: UsbEspClient,
    private val journal: EventJournal,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    /** Everything the console needs, and nothing it cannot verify. */
    data class View(
        val preference: String = "AUTO",
        val mode: String = EspControlMode.AUTO_BLE.name,
        val selected: String = "NONE",
        val active: String = "NONE",
        val espOwner: String = "UNKNOWN",
        val handoff: String = HandoffState.IDLE.name,
        val reason: String = "",
        val holding: Boolean = false,
        /**
         * Which control surface owns the live press, or null when nothing is held. Published so a
         * caller can tell "the operator is pressing" from "I am pressing" without keeping a second
         * copy of that fact — a mirror goes stale the moment the press ends anywhere else.
         */
        val holdOwner: String? = null,
        val transfer: String? = null,
        val wifiConnected: Boolean = false,
        val bleConnected: Boolean = false,
        val wifiFresh: Boolean = false,
        val bleFresh: Boolean = false,
        val wifiRtt: Long? = null,
        val bleRtt: Long? = null,
        val wifiScore: Int = 0,
        val bleScore: Int = 0,
        val wifiReasons: List<String> = emptyList(),
        val bleReasons: List<String> = emptyList(),
        val handoffs: Int = 0,
        val lastHandoff: String = "",
        val foreignOwner: Boolean = false,
        /** A safety STOP is owed because no connected link could carry it; visible in the console. */
        val stopPending: Boolean = false,
    )

    private val coordinator = DualLinkCoordinator(
        // Q8 (#549): the motion scorer gets the same 2 s freshness budget as the snapshots and a
        // symmetric 10 s recovery dwell, so a link that comes back does not flap the channel again.
        manager = DualLinkManager(freshMs = TELEMETRY_FRESH_MS, hysteresisMs = 10_000L),
        handoff = MotionHandoff(maxHandoffPauseMs = Long.MAX_VALUE)
    ).apply { preference = LinkPreference.AUTO }
    private var controlMode = EspControlMode.AUTO_BLE
    private val mutable = MutableStateFlow(View())
    val view = mutable.asStateFlow()

    /**
     * Health ranking for the **task** link, independent of the motion scorer's hysteresis state: a
     * submission only needs to know which transport is usable *now*. Freshness uses the same 2 s
     * budget as the motion snapshots.
     */
    private val taskLinkScorer = DualLinkManager(freshMs = TELEMETRY_FRESH_MS)

    /**
     * WO-Q3: one same-boot monotonic `stopCounter` across both links, so a lagging BLE sample can
     * never pull the value back below what Wi-Fi already reported. A boot change resets it.
     */
    private val stopCounters = StopCounterAggregator()

    private var loop: Job? = null
    @Volatile private var holding = false
    private var intent: MotionIntent? = null
    /**
     * Which control surface started the current press. This controller has exactly one motion slot, so
     * without an owner a second surface would silently overwrite the first one's intent and whichever
     * released first would stop both. Safety surfaces (STOP / emergency) deliberately bypass this.
     */
    private var ownership = PressOwnership()
    private var renewalLink: LinkId? = null
    /** The target the running renewal loop serves, so an unchanged tick never restarts it. */
    private var renewal: MotionIntent? = null
    private var handoffs = 0
    private var lastHandoff = ""
    // Per-link, not global: one dead Wi-Fi link used to consume the shared throttle and push the
    // BLE hand-over 150 ms (TRANSFER) / 250 ms (ARM) further out on every press (ruling #548 Q7).
    private val lastTransferAtByLink = mutableMapOf<LinkId, Long>()
    private val lastArmAtByLink = mutableMapOf<LinkId, Long>()
    private var lastTickAtMs = 0L
    private var rampStartedAtMs = 0L
    private var rampOnHandoff = false
    /** Baseline of the clients' ack clocks when this press began, so an old ack cannot leak in. */
    private var ackBaseline = 0L
    /** Last moment a control frame for this press was acknowledged. Transport evidence, not a decision. */
    private var pressAcceptedAtMs = 0L
    private var pressStopCounter: Long? = null
    /** WP-C2 caller tag of the release/neutralise currently in flight (pad release unless a STOP path set it). */
    private var releaseTag: StopCallerTag = StopCallerTag.DIR_PAD_RELEASE

    /**
     * A transport-neutral read of ESP identity, control ownership and STOP evidence.
     * This is observational, NOT a new lease or a replacement for the ESP's motor gate.
     */
    fun navigationTaskStatus(): EspTaskLinkStatus {
        val nowMs = now()
        if (controlMode == EspControlMode.USB_ONLY) {
            val s = usb.state.value
            val fresh = s.connection == "CONNECTED" && s.boot > 0 && s.receivedAtMs > 0 &&
                nowMs - s.receivedAtMs in 0..TELEMETRY_FRESH_MS
            val ready = fresh && s.enabled && !s.fault && !s.armed && !holding &&
                s.stopAck && s.stopCounter != null && !worldStopLatched()
            return EspTaskLinkStatus(controlMode, if (fresh) "USB" else null,
                s.boot.takeIf { fresh }, fresh, ready, s.owner, s.fault, s.armed,
                holding, s.stopAck, s.stopCounter, if (s.stopAck) "ESP_ACK_STOP" else "UNCONFIRMED",
                if (ready) "READY" else if (fresh) "TASK_LINK_NOT_READY" else "USB_UNAVAILABLE",
                firmwareBootId = s.status?.optLong("bootId", -1L)?.takeIf { it >= 0L },
                activeGoalId = s.status?.optLong("activeGoalId", -1L)?.takeIf { it >= 0L },
                lastFinishedGoalId = s.status?.optLong("lastFinishedGoalId", -1L)?.takeIf { it >= 0L },
                lastGoalSuccess = s.status?.takeIf { it.has("lastGoalSuccess") }?.optBoolean("lastGoalSuccess"),
                lastGoalReason = s.status?.optString("lastGoalReason", "")?.takeIf { it.isNotBlank() },
                lastStopPath = s.status?.optString("lastStopPath", "")?.takeIf { it.isNotBlank() },
                lastStopOrigin = s.status?.optString("lastStopOrigin", "")?.takeIf { it.isNotBlank() },
                lastStopDetail = s.status?.optString("lastStopDetail", "")?.takeIf { it.isNotBlank() },
                estopLatched = s.status?.optJSONObject("estop")?.let { it.optBoolean("latched", false) })
        }
        val w = wifi.state.value
        val b = ble.state.value
        // Freshness is whichever authoritative sample is newest: /api/status (receivedAt) or the
        // live telemetry poll (lastRobotAtMs). Using receivedAt alone made a healthy Wi-Fi link
        // flicker fresh/stale every couple of seconds whenever exploration was polling odom only.
        val wifiFreshAt = maxOf(w.lastRobotAtMs, w.receivedAt)
        val wf = w.connection == "CONNECTED" && w.boot > 0L && wifiFreshAt > 0L &&
            nowMs - wifiFreshAt in 0..TELEMETRY_FRESH_MS
        val bs = b.telemetry
        val bf = b.connection == "CONNECTED" && b.fresh && bs != null &&
            b.receivedAt > 0L && nowMs - b.receivedAt in 0..TELEMETRY_FRESH_MS
        val conflict = wf && bf && w.boot != bs?.boot
        // Fresh is not the same as healthy: a Wi-Fi link that is up but has lost acknowledged
        // control frames or blows the RTT budget must not keep winning task submission over a
        // healthy BLE link. Rank both with the same scorer the motion path uses.
        val wifiTaskScore = if (wf) taskLinkScorer.score(LinkObservation(
            link = LinkId.WIFI, connected = true, authenticated = true,
            rttMs = w.roundTripMs,
            ackTimeouts = if (w.error.startsWith("CONTROL_ACK") || w.error.endsWith("ACK_TIMEOUT")) 1 else 0,
            recentFailures = if (w.reconnectAttempts > 0) 1 else 0,
            telemetryAtMs = w.receivedAt,
        ), nowMs) else null
        val bleTaskScore = if (bf) taskLinkScorer.score(LinkObservation(
            link = LinkId.BLE, connected = true, authenticated = true,
            rttMs = null,
            ackTimeouts = if (b.error == "CONTROL_SESSION_LOST" || b.motionResult.endsWith("_INVALID_REPLY")) 1 else 0,
            recentFailures = if (b.error == "CONTROL_SESSION_LOST") 1 else 0,
            telemetryAtMs = b.receivedAt,
        ), nowMs) else null
        val selected = if (conflict) null else when (controlMode) {
            EspControlMode.USB_ONLY -> null
            EspControlMode.BLE_ONLY -> if (bf) "BLE" else null
            EspControlMode.WIFI_ONLY -> if (wf) "WIFI" else null
            // 自动择优：两条都存活时按健康度排名，Wi-Fi 健康通常胜出（RTT 可测），
            // Wi-Fi 掉线/降级时自动落到 BLE，恢复后经滞后窗口自动切回。
            EspControlMode.AUTO_BLE -> when (chooseAutoTaskLink(wifiTaskScore, bleTaskScore)) {
                TaskLinkChoice.WIFI -> "WIFI"
                TaskLinkChoice.BLE -> "BLE"
                null -> null
            }
        }
        val boot = when (selected) { "BLE" -> bs?.boot; "WIFI" -> w.boot; else -> null }
        val owner = when (selected) {
            "BLE" -> when (bs?.source) { 0 -> "NONE"; 1 -> "BLE"; 2 -> "WIFI"; 3 -> "USB"; else -> "UNKNOWN" }
            "WIFI" -> w.owner
            else -> "UNKNOWN"
        }
        val fault = conflict || when (selected) {
            "BLE" -> bs?.fault != false
            "WIFI" -> w.fault
            else -> true
        }
        val armed = when (selected) { "BLE" -> bs?.armed == true; "WIFI" -> w.armed; else -> false }
        // WO-Q3: the counter is not taken from the selected link alone. Both fresh transports report
        // the firmware's one global STOP counter, but BLE's STATUS refresh (750–1000 ms) can lag
        // Wi-Fi's; keeping the same-boot maximum prevents that cache from looking like a new STOP.
        val stopCounter = stopCounters.observe(
            boot = boot,
            candidates = listOf(
                w.stopCounter.takeIf { wf },
                bs?.stopCounter.takeIf { bf },
            ),
        )
        val stopAck = when (selected) {
            "BLE" -> b.stopResult
            "WIFI" -> w.stopAck
            else -> "UNAVAILABLE"
        }
        val stopAcknowledged = when (selected) {
            "BLE" -> b.stopResult in setOf("NOT_SENT", "ACK_ACCEPTED") && b.estopLatched != true
            "WIFI" -> w.stopAck in setOf("NOT_SENT", "ESP_ACK_STOP", "HTTP_ACK_STOP") ||
                w.stopAck == "ESP_ACK_ESTOP" && w.estopLatched == false
            else -> false
        }
        val ready = boot != null && stopCounter != null && stopAcknowledged && !fault &&
            !holding && !mutable.value.foreignOwner && !worldStopLatched() &&
            (if (selected == "BLE") bs?.enabled == true else w.enabled)
        return EspTaskLinkStatus(
            mode = controlMode, taskLink = selected, boot = boot,
            available = selected != null, readyToSubmit = ready,
            owner = owner, fault = fault, armed = armed, holding = holding,
            stopAcknowledged = stopAcknowledged, stopCounter = stopCounter,
            stopAck = stopAck,
            reason = when {
                conflict -> "ESP_BOOT_CONFLICT"
                selected == null -> "TASK_LINK_UNAVAILABLE"
                worldStopLatched() -> "STOP_LATCHED"
                !ready -> "TASK_LINK_NOT_READY"
                else -> "READY"
            },
            firmwareBootId = when (selected) { "BLE" -> bs?.bootId; "WIFI" -> w.firmwareBootId; else -> null },
            activeGoalId = when (selected) { "BLE" -> bs?.activeGoalId; "WIFI" -> w.activeGoalId; else -> null },
            lastFinishedGoalId = when (selected) { "BLE" -> bs?.lastFinishedGoalId; "WIFI" -> w.lastFinishedGoalId; else -> null },
            lastGoalSuccess = when (selected) { "BLE" -> bs?.lastGoalSuccess; "WIFI" -> w.lastGoalSuccess; else -> null },
            lastGoalReason = when (selected) { "BLE" -> bs?.lastGoalReason; "WIFI" -> w.lastGoalReason; else -> null },
            lastStopPath = when (selected) { "BLE" -> bs?.lastStopPath; "WIFI" -> w.lastStopPath; else -> null },
            lastStopOrigin = when (selected) { "BLE" -> bs?.lastStopOrigin; "WIFI" -> w.lastStopOrigin; else -> null },
            lastStopDetail = when (selected) { "BLE" -> bs?.lastStopDetail; "WIFI" -> w.lastStopDetail; else -> null },
            estopLatched = when (selected) { "BLE" -> b.estopLatched; "WIFI" -> w.estopLatched; else -> null },
        )
    }

    /**
     * BLE_ONLY pins *motion commands* to BLE, not read-only diagnostics. A boot-matched Wi-Fi
     * /api/goal can serve as the status fallback when old firmware/GATT cannot return TASKSTATUS.
     * Neither read acquires ownership or changes the selected motion transport.
     */
    suspend fun queryFiniteGoal(expectedBoot: Long): JSONObject? {
        if (controlMode == EspControlMode.USB_ONLY)
            return usb.readFiniteGoal()?.takeIf { it.optLong("boot", -1) == expectedBoot }
        val link = navigationTaskStatus()
        val primary = if (link.boot == expectedBoot) when (link.taskLink) {
            "BLE" -> ble.readFiniteGoal()
            "WIFI" -> wifi.readFiniteGoal()
            else -> null
        } else null
        if (primary?.optLong("boot", -1L) == expectedBoot) return primary
        if (link.taskLink == "WIFI") return null

        val w = wifi.state.value
        val age = now() - w.receivedAt
        if (w.connection != "CONNECTED" || w.boot != expectedBoot ||
            w.receivedAt <= 0L || age !in 0..TELEMETRY_FRESH_MS) return null
        return wifi.readFiniteGoal()?.takeIf { it.optLong("boot", -1L) == expectedBoot }
    }

    suspend fun queryFiniteGoalById(id: Int, expectedBoot: Long): JSONObject? {
        if (id <= 0) return null
        if (controlMode == EspControlMode.USB_ONLY)
            return usb.readFiniteGoalById(id)?.takeIf {
                it.optLong("boot", -1) == expectedBoot && it.optInt("id", -1) == id
            }
        val link = navigationTaskStatus()
        val primary = if (link.boot == expectedBoot) when (link.taskLink) {
            "BLE" -> ble.readFiniteGoalById(id)
            "WIFI" -> wifi.readFiniteGoalById(id)
            else -> null
        } else null
        if (primary != null && primary.optLong("boot", -1L) == expectedBoot &&
            primary.optInt("id", -1) == id) return primary
        if (link.taskLink == "WIFI") return null
        val w = wifi.state.value
        val age = now() - w.receivedAt
        if (w.connection != "CONNECTED" || w.boot != expectedBoot ||
            w.receivedAt <= 0L || age !in 0..TELEMETRY_FRESH_MS) return null
        return wifi.readFiniteGoalById(id)?.takeIf {
            it.optLong("boot", -1L) == expectedBoot && it.optInt("id", -1) == id
        }
    }

    /** Submit once, using the same ESP finite-task execution engine on both transports. */
    suspend fun submitFiniteGoal(command: String, expectedBoot: Long? = null): EspTaskSubmission {
        val status = navigationTaskStatus()
        val id = EspTaskSubmission.parseId(command)
        if (expectedBoot != null && expectedBoot != status.boot)
            return EspTaskSubmission(EspTaskSubmissionState.UNKNOWN, id, status.boot,
                status.taskLink ?: "NONE", "BOOT_CHANGED")
        if (!status.available || status.boot == null)
            return EspTaskSubmission(EspTaskSubmissionState.UNKNOWN, id, null, "NONE", status.reason)
        if (!status.readyToSubmit)
            return EspTaskSubmission(EspTaskSubmissionState.REJECTED, id, status.boot,
                status.taskLink ?: "NONE", status.reason)
        return when (status.taskLink) {
            "USB" -> usb.submitFiniteGoal(command, status.boot)
            "BLE" -> ble.submitFiniteGoal(command, status.boot)
            "WIFI" -> wifi.submitFiniteGoal(command, status.boot)
            else -> EspTaskSubmission(EspTaskSubmissionState.UNKNOWN, id, status.boot, "NONE", "NO_LINK")
        }
    }

    /**
     * Navigation telemetry is independent of the task command link.
     * AUTO_BLE reads fresh Wi-Fi telemetry first; any failed/stale Wi-Fi sample can use BLE.
     * Strict modes never cross over to the other transport.
     */
    suspend fun readNavigationOdometry(maxAgeMs: Long = 500L): EspNavigationReading? {
        if (controlMode == EspControlMode.USB_ONLY) return usb.navigation("ODOM", maxAgeMs)
        if (maxAgeMs !in 1L..5_000L || navigationTaskStatus().reason == "ESP_BOOT_CONFLICT") return null
        if (controlMode != EspControlMode.BLE_ONLY) {
            readWifiNavigationReading("ODOM", maxAgeMs)?.let { return it }
            if (controlMode == EspControlMode.WIFI_ONLY) return null
        }
        return readBleNavigationOdometry(maxAgeMs)?.let {
            EspNavigationReading(it.raw, "BLE", it.boot, it.sampledAtMs, it.espAtMs,
                it.originId, it.hostReceivedAtMs, it.conservativeAgeMs)
        }
    }

    suspend fun readNavigationImu(maxAgeMs: Long = 500L): EspNavigationReading? {
        if (controlMode == EspControlMode.USB_ONLY) return usb.navigation("IMU", maxAgeMs)
        if (maxAgeMs !in 1L..5_000L || navigationTaskStatus().reason == "ESP_BOOT_CONFLICT") return null
        if (controlMode != EspControlMode.BLE_ONLY) {
            readWifiNavigationReading("IMU", maxAgeMs)?.let { return it }
            if (controlMode == EspControlMode.WIFI_ONLY) return null
        }
        return readBleNavigationImu(maxAgeMs)?.let {
            EspNavigationReading(it.raw, "BLE", it.boot, it.sampledAtMs, it.espAtMs,
                it.originId, it.hostReceivedAtMs, it.conservativeAgeMs)
        }
    }

    private suspend fun readWifiNavigationReading(kind: String, maxAgeMs: Long): EspNavigationReading? {
        val modeAtStart = controlMode
        val before = wifi.state.value
        val begin = now()
        if (before.connection != "CONNECTED" || before.boot <= 0L || before.receivedAt <= 0L ||
            begin - before.receivedAt !in 0..TELEMETRY_FRESH_MS) return null
        val raw = (if (kind == "ODOM") wifi.readInstantOdometry() else wifi.readInstantImu())
            ?: return null
        val end = now()
        val after = wifi.state.value
        if (controlMode != modeAtStart || after.connection != "CONNECTED" || after.boot != before.boot ||
            raw.optLong("boot", -1L) != before.boot ||
            !raw.optBoolean(if (kind == "ODOM") "valid" else "imuValid")) return null
        val espAt = raw.optLong("at", -1L)
        val sampled = raw.optLong("sampledAtMs", -1L)
        val age = raw.optLong("ageMs", -1L)
        val conservativeAge = EspNavigationClock.conservativeAgeMs(
            espAt, sampled, age, end - begin) ?: return null
        if (conservativeAge > maxAgeMs) return null
        val origin = if (kind == "ODOM") raw.optLong("originId", -1L).takeIf { it > 0 } else null
        if (kind == "ODOM" && origin == null) return null
        val observed = navigationTaskStatus()
        if (observed.reason == "ESP_BOOT_CONFLICT" || observed.boot != before.boot) return null
        return EspNavigationReading(raw, "WIFI", before.boot, sampled, espAt, origin,
            end, conservativeAge)
    }

    /** Unfiltered ESP metadata and conservative sample age; only BLE is used here. */
    suspend fun readBleNavigationOdometry(maxAgeMs: Long = 500L): EspBleNavigationSample? {
        if (controlMode == EspControlMode.WIFI_ONLY || controlMode == EspControlMode.USB_ONLY) return null
        val mode = controlMode
        if (navigationTaskStatus().reason == "ESP_BOOT_CONFLICT") return null
        val boot = ble.state.value.telemetry?.boot ?: return null
        return ble.readNavigationOdometry(maxAgeMs)?.takeIf {
            // Read-only data validates its own boot and sample age. It grants no motion authority.
            it.boot == boot && controlMode == mode && ble.state.value.telemetry?.boot == boot &&
                navigationTaskStatus().reason != "ESP_BOOT_CONFLICT"
        }
    }

    suspend fun readBleNavigationImu(maxAgeMs: Long = 500L): EspBleNavigationSample? {
        if (controlMode == EspControlMode.WIFI_ONLY || controlMode == EspControlMode.USB_ONLY) return null
        val mode = controlMode
        if (navigationTaskStatus().reason == "ESP_BOOT_CONFLICT") return null
        val boot = ble.state.value.telemetry?.boot ?: return null
        return ble.readNavigationImu(maxAgeMs)?.takeIf {
            it.boot == boot && controlMode == mode && ble.state.value.telemetry?.boot == boot &&
                navigationTaskStatus().reason != "ESP_BOOT_CONFLICT"
        }
    }

    @Synchronized
    fun setControlMode(mode: EspControlMode) {
        if (mode != controlMode) {
            if (holding) releasePress("ESP control mode changed", StopCallerTag.TRANSPORT_TIMEOUT)
            controlMode = mode
            coordinator.preference = when (mode) {
                EspControlMode.WIFI_ONLY -> LinkPreference.PREFER_WIFI
                EspControlMode.BLE_ONLY, EspControlMode.USB_ONLY -> LinkPreference.PREFER_BLE
                // 双通道自动择优：不是固定一条，也不是“只用 BLE”。
                EspControlMode.AUTO_BLE -> LinkPreference.AUTO
            }
            tickNow()
        }
        // 让双链路判定持续运行：即使没人按住，也持续给出“下一次按压会走哪条”，
        // 切换结果才能被界面和 logcat 观察到。
        ensureLoop()
    }

    fun setPreference(preference: LinkPreference) {
        coordinator.preference = preference
        publish(lastTick)
    }

    /**
     * A control surface started pressing a motion control.
     *
     * @param owner identifies the surface (see [LOCAL_OWNER]). A press that is already owned by a
     *   **different** surface is not stolen: this returns false and the existing intent is left alone,
     *   so a second driver can never take over silently.
     * @return true when this surface now owns the press, false when it was refused.
     */
    @Synchronized
    fun beginHold(intent: MotionIntent, owner: String = LOCAL_OWNER): Boolean {
        if (!ownership.mayTakeBy(owner)) return false
        if (!holding) {
            holding = true
            ownership = ownership.takenBy(owner)
            coordinator.reset()
            // Evidence is scoped to this press: the clients' ack clocks are monotonic across presses,
            // so a fresh press must ignore anything older than its own start.
            ackBaseline = maxOf(wifi.lastMotionAckAtMs, ble.lastMotionAckAtMs)
            pressAcceptedAtMs = 0
            pressStopCounter = reportedStopCounter(now())
            // The idle loop may be up to a whole idle interval into its delay. Restart it so the next
            // tick is a holding tick; the ack of that old delay must not be measured as a press gap.
            loop?.cancel()
            loop = null
            // Both the first command and the stall budget start at the press, not at the last idle
            // tick: otherwise an idle gap close to the 500 ms stall limit looked like a stalled
            // press and the pad waited for the loop to wake.
            lastTickAtMs = now()
            // A fresh press must not inherit the previous press's ARM throttle: a re-press within
            // ARM_INTERVAL_MS used to skip its own ARM and wait for the window to reopen (Q7).
            lastArmAtByLink.clear()
            journal.record("link", "HoldBegin", state = describe(intent))
        }
        this.intent = intent
        if (controlMode == EspControlMode.USB_ONLY) usb.hold(intent)
        ensureLoop()
        // Apply the press now instead of waiting for the running loop's next delay.
        tickNow()
        return true
    }

    fun holdsPress(owner: String): Boolean = holding && ownership.owner == owner

    /**
     * A control surface released, the gesture was cancelled, or the page went away.
     *
     * A surface that does not own the current press is ignored, so a remote driver cannot stop the
     * operator's live press (and vice versa). Safety surfaces use [cancelAll] instead, which always wins.
     *
     * **The [owner] default is a hazard for non-local callers**: a remote release that forgets to pass
     * [REMOTE_OWNER] is read as a local release, and a local release does own the press, so it would
     * release. The reverse case is worse — a remote release would be silently dropped as "not mine".
     * Every non-local caller MUST pass its own owner explicitly, and must pass the same value it gave
     * to [beginHold].
     */
    @Synchronized
    fun endHold(reason: String, owner: String = LOCAL_OWNER) {
        if (!holding) return
        if (!ownership.mayReleaseBy(owner)) return
        releasePress(reason, StopCallerTag.DIR_PAD_RELEASE)
    }

    /**
     * Unconditional release for the safety surfaces (STOP, emergency, page disposal, view-model
     * cleanup). These must never be blocked by press ownership.
     *
     * Synchronized with [tickNow]: a STOP that lands between a tick's decision and its renewal must
     * not be overwritten by a tick that still believes the press is live.
     */
    @Synchronized
    fun cancelAll(reason: String, callerTag: StopCallerTag) {
        releaseTag = callerTag
        releasePress(reason, callerTag)
    }

    /**
     * Neutralise every transport without ending a press decision.
     *
     * This is the only path a page teardown / background transition is allowed to use instead of
     * calling the clients' raw motion entries directly; each link is isolated so one failing link
     * cannot short-circuit the others.
     */
    @Synchronized
    fun releaseAll(reason: String, callerTag: StopCallerTag) {
        releaseTag = callerTag
        cancelAll(reason, callerTag)
        if (controlMode == EspControlMode.USB_ONLY) runCatching { usb.release(callerTag) }
        runCatching { wifi.releaseHold() }
        runCatching { ble.releaseHoldMotion(callerTag) }
        journal.record("link", "ReleaseAll", state = reason)
    }

    private fun releasePress(reason: String, callerTag: StopCallerTag) {
        if (!holding) return
        releaseTag = callerTag
        if (controlMode == EspControlMode.USB_ONLY) runCatching { usb.release(callerTag) }
        holding = false
        ownership = ownership.released()
        intent = null
        coordinator.reset()
        stopRenewal()
        pressAcceptedAtMs = 0
        rampOnHandoff = false
        // Only an explicit neutral is sent here; the STOP path belongs to the safety surfaces.
        journal.record("link", "HoldEnd", state = reason)
        tickNow()
    }

    private fun ensureLoop() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (isActive) {
                tickNow()
                delay(if (holding) TICK_HOLDING_MS else TICK_IDLE_MS)
            }
        }
    }

    private var lastTick: Tick = Tick(SystemClock.elapsedRealtime(), emptyList(), EspOwnership.Unknown)

    private data class Tick(val nowMs: Long, val snapshots: List<LinkSnapshot>, val espOwner: EspOwnership, val foreignOwner: Boolean = false)

    @Synchronized
    fun tickNow() {
        val nowMs = now()
        // A stalled app must not look like an uninterrupted press. The tick loop is the app's own
        // liveness signal, so a gap larger than the budget ends the press instead of quietly
        // resuming motion that the operator can no longer see.
        val gap = if (lastTickAtMs > 0) nowMs - lastTickAtMs else 0L
        lastTickAtMs = nowMs
        if (holding && gap > STALL_LIMIT_MS) {
            journal.record("link", "HoldStalled", state = "gapMs=$gap")
            if (controlMode == EspControlMode.USB_ONLY) usb.stop(StopCallerTag.TRANSPORT_TIMEOUT, "HOLD_STALLED")
            holding = false
            // The stall ends the press just as a release does, so ownership has to end with it.
            // Leaving it set made a later remote RELEASE believe it owned a press that no longer existed.
            ownership = ownership.released()
            intent = null
            coordinator.reset()
            stopRenewal()
            pressAcceptedAtMs = 0
        }
        if (controlMode == EspControlMode.USB_ONLY) {
            val s = usb.state.value
            // During a live press, U1 polling is intentionally paused: the
            // fresh W1 ACK is the liveness signal, not a stale STATUS sample.
            val freshStatus = s.receivedAtMs > 0 &&
                nowMs - s.receivedAtMs in 0..TELEMETRY_FRESH_MS
            val freshManual = holding && s.lastControlAckAtMs > 0 &&
                nowMs - s.lastControlAckAtMs in 0..500L
            val connected = s.connection == "CONNECTED" && (freshStatus || freshManual)
            if (holding && (!connected || s.fault || worldStopLatched())) {
                releasePress("USB link lost or stopped", StopCallerTag.TRANSPORT_TIMEOUT)
                return
            }
            mutable.value = View(mode = controlMode.name,
                preference = "USB_ONLY", selected = if (connected) "USB" else "NONE",
                active = if (connected && holding) "USB" else "NONE",
                espOwner = if (connected) s.owner else "UNKNOWN",
                handoff = HandoffState.IDLE.name,
                reason = if (connected) "USB_DIRECT" else s.error.ifBlank { "USB_NOT_CONNECTED" },
                holding = holding, holdOwner = ownership.owner,
                wifiConnected = wifi.state.value.connection == "CONNECTED",
                bleConnected = ble.state.value.connection == "CONNECTED",
                foreignOwner = false)
            return
        }
        val owner = espOwnership(nowMs)
        val snapshots = listOf(wifiSnapshot(nowMs), bleSnapshot(nowMs))
        sampleAcceptedControl()
        // A different BLE/Wi-Fi session may simply be this Mi9's previous connection.
        // The ESP will reject TAKEOVER while a real motion lease is active; a stale session
        // number must not block the attempt before it reaches the firmware.
        // Physical USB bench ownership remains exclusive.
        val foreign = (owner as? EspOwnership.Held)?.link == LinkId.USB
        lastTick = Tick(nowMs, snapshots, owner, foreign)
        val stopCounter = reportedStopCounter(nowMs)
        val externalStop = holding && pressStopCounter != null && stopCounter != null && stopCounter != pressStopCounter
        if (holding && pressStopCounter == null) pressStopCounter = stopCounter
        val currentIdentity = identity(snapshots)
        val output = coordinator.tick(
            DualLinkCoordinator.Input(
                nowMs = nowMs,
                snapshots = snapshots,
                holding = holding,
                intent = intent,
                // While the gesture is down the intent is refreshed every tick; the pad, the page
                // teardown and the lifecycle observer are the only things that can end it.
                intentRenewedAtMs = if (holding) nowMs else 0,
                stopLatched = worldStopLatched() || externalStop || holding && pressAcceptedAtMs > 0 &&
                    renewalLink == LinkId.WIFI && (wifi.state.value.watchdogExpired ||
                        wifi.state.value.firmware == EspWifiClient.MANUAL_PI_FIRMWARE &&
                            !wifi.state.value.motionPermit),
                // Fault and latch are controller-wide safety facts, not per-network properties; the
                // coordinator consumes the per-link fault field itself.
                fault = currentIdentity == "IDENTITY_CONFLICT",
                foreignOwner = foreign,
                identity = currentIdentity,
                espOwnership = owner,
                lastAcceptedControlAtMs = pressAcceptedAtMs,
                // B5e-11: required-link loss and the HANDOFF_PAUSE_MS hard stop are physical
                // safety bounds. The coordinator no longer lets this flag bypass them.
                allowPersistentHandoff = false,
                requiredLink = when (controlMode) {
                    EspControlMode.USB_ONLY -> null
                    EspControlMode.BLE_ONLY -> LinkId.BLE
                    EspControlMode.WIFI_ONLY -> LinkId.WIFI
                    EspControlMode.AUTO_BLE -> if (wifi.state.value.firmware == EspWifiClient.MANUAL_PI_FIRMWARE ||
                        ble.state.value.telemetry?.firmware == EspWifiClient.MANUAL_PI_FIRMWARE) LinkId.WIFI else null
                },
            )
        )
        execute(output.action)
        if (output.stopPending != lastStopPending) {
            lastStopPending = output.stopPending
            journal.record("link",
                if (lastStopPending) "SafetyStopPending" else "SafetyStopDelivered",
                state = output.reason)
        }
        publish(lastTick, output)
    }

    /** Last published stop-owed state, so the journal records one transition, not every tick. */
    private var lastStopPending = false

    private fun execute(action: ControlAction) {
        when (action) {
            is ControlAction.Renew -> renewOn(action.link, action.intent)
            is ControlAction.Transfer -> { stopRenewal(neutralize = false); attemptTransfer(action.link) }
            is ControlAction.Stop -> {
                // WP-C2: a pad release and a link/lease failure both end in a STOP; name which.
                val tag = if (action.reason == "松手停止") StopCallerTag.DIR_PAD_RELEASE
                else StopCallerTag.TRANSPORT_TIMEOUT
                // Tag first: the BLE neutralise inside stopRenewal() sends its own STOP, and it
                // must carry this caller, not the stale/default releaseTag. Otherwise one release
                // or timeout can emit two BLE STOPs, the first mis-attributed.
                releaseTag = tag
                // Neutralise here would emit a second STOP on the same link: perhapsStop() below
                // already stops every connected channel, and the measured result was two BLE
                // STOPs 130 ms apart - each a full ATT write+read plus an epoch bump, which then
                // delayed the NEXT press's TAKEOVER by ~1.1 s. Only cancel renewals here; the
                // per-link STOP carrying the operator's tag is the one in perhapsStop().
                stopRenewal(neutralize = false)
                perhapsStop(tag, action.reason)
            }
            is ControlAction.Refused -> stopRenewal(neutralize = false)
            ControlAction.None -> stopRenewal()
        }
    }

    private fun renewOn(link: LinkId, intent: MotionIntent) {
        val drive = intent as? MotionIntent.Drive
        if (drive == null) {
            // Single-wheel holds are not carried across a link change: the ESP is holding a specific
            // wheel and its lease ends it, so refusing beats re-targeting a different physical wheel.
            stopRenewal()
            return
        }
        if (renewalLink != link) {
            // A link reacquired during the same live press resumes from zero PWM, not a cached burst.
            rampOnHandoff = pressAcceptedAtMs > 0L
            rampStartedAtMs = now()
            // Changing links stops the old loop first, so only one renewal can ever be in flight, and
            // only then does the new owner take over.
            stopRenewal()
            renewalLink = link
            handoffs += 1
            if (handoffs > 1) {
                lastHandoff = "已由 $link 接管（第 ${handoffs - 1} 次）"
                journal.record("link", "HandoffResumed", state = "link=$link")
            }
        }
        val previousTarget = renewal
        val scale = if (rampOnHandoff) ((now() - rampStartedAtMs).toFloat() / 450f).coerceIn(0f, 1f) else 1f
        if (scale >= 1f) rampOnHandoff = false
        val output = if (scale < 1f) MotionIntent.Drive((drive.left * scale).toInt(), (drive.right * scale).toInt()) else drive
        if (renewalLink == link && previousTarget != null && previousTarget != output) {
            // A changed target must replace the running loop, never be served by the old one.
            journal.record("link", "HoldRetarget", state = "link=$link ${describe(intent)}")
        }
        when (link) {
            LinkId.WIFI -> {
                val state = wifi.state.value
                if (state.motionPermit && state.armed && state.owner == "WIFI") {
                    // The client keeps one loop per target, so calling this every tick is safe and a
                    // changed target replaces the loop rather than the old one continuing to run.
                    wifi.hold(output.left, output.right)
                    renewal = output
                } else armIfStale(LinkId.WIFI)
            }
            LinkId.BLE -> {
                val state = ble.state.value
                if (state.motionOwned && state.telemetry?.armed == true) {
                    ble.holdMotion(output.left, output.right)
                    renewal = output
                } else armIfStale(LinkId.BLE)
            }
            // The serial bench is a real ESP owner but never this app's control channel, so it can
            // never appear here. Refusing loudly beats silently renewing on the wrong transport.
            LinkId.USB -> journal.record("link", "RenewRefused", state = "usb is not an app control channel")
        }
    }

    /**
     * Sample the transports' acknowledged-frame clocks. This is the only evidence that motion was
     * really running, and it is what the coordinator measures an outage from.
     */
    private fun sampleAcceptedControl() {
        val ack = when (renewalLink) {
            LinkId.WIFI -> wifi.lastMotionAckAtMs
            LinkId.BLE -> ble.lastMotionAckAtMs
            LinkId.USB, null -> 0L
        }
        if (ack > ackBaseline) pressAcceptedAtMs = maxOf(pressAcceptedAtMs, ack)
    }

    /**
     * The new owner of a hand-over must be armed by the same operator gesture: a plain reconnect may
     * never ARM, but continuing a press the operator is still holding may.
     */
    private fun armIfStale(link: LinkId) {
        // ARM is only ever sent to a link that actually holds the session. A refused hand-over must not
        // lead to an ARM/DRIVE attempt on a link the ESP still considers a bystander.
        val owns = when (link) {
            LinkId.WIFI -> wifi.state.value.motionOwned
            LinkId.BLE -> ble.state.value.motionOwned
            LinkId.USB -> false
        }
        if (!owns) return
        val nowMs = now()
        if (nowMs - (lastArmAtByLink[link] ?: 0L) < ARM_INTERVAL_MS) return
        lastArmAtByLink[link] = nowMs
        when (link) {
            LinkId.WIFI -> wifi.arm()
            LinkId.BLE -> ble.armMotion()
            LinkId.USB -> Unit
        }
    }

    private fun stopRenewal(neutralize: Boolean = true) {
        if (renewalLink == null) return
        when (renewalLink) {
            LinkId.WIFI -> if (neutralize) wifi.releaseHold() else wifi.pauseMotionRenewalForDiagnostics()
            LinkId.BLE -> if (neutralize) ble.releaseHoldMotion(releaseTag) else ble.pauseMotionRenewal()
            LinkId.USB, null -> Unit
        }
        renewalLink = null
        renewal = null
    }

    private fun perhapsStop(tag: StopCallerTag, detail: String? = null) {
        if (controlMode == EspControlMode.USB_ONLY) { runCatching { usb.stop(tag, detail) }; return }
        // STOP is global: also use the surviving link when the last control link cannot answer.
        // Each channel is isolated: a client that throws must not prevent the other STOP from
        // reaching the ESP, which is the whole point of a multi-channel emergency cut.
        if (wifi.state.value.connection == "CONNECTED") runCatching { wifi.stop(tag, detail) }
        if (ble.state.value.connection == "CONNECTED") runCatching { ble.stop(tag, detail) }
    }

    /** Refused hand-overs are retried: the ESP answers `OWNER_ACTIVE` until the old lease has lapsed. */
    private fun attemptTransfer(link: LinkId) {
        val nowMs = now()
        // Guard (ruling #548 Q7): only the chosen target, and only when it can actually carry
        // control right now. Sending TAKEOVER to a link that is down or holding (connected but its
        // telemetry/ACK went stale) cost the press a measured 377 ms before the BLE hand-over was
        // even attempted. A skipped attempt must not consume the per-link throttle either.
        val ready = when (link) {
            LinkId.WIFI -> wifiSnapshot(nowMs).let { it.connected && it.authenticated && it.telemetryAtMs != null }
            LinkId.BLE -> bleSnapshot(nowMs).let { it.connected && it.authenticated && it.telemetryAtMs != null }
            LinkId.USB -> false
        }
        if (!ready) {
            journal.record("link", "TransferSkipped", state = "link=$link not-ready")
            return
        }
        if (nowMs - (lastTransferAtByLink[link] ?: 0L) < TRANSFER_INTERVAL_MS) return
        lastTransferAtByLink[link] = nowMs
        when (link) {
            LinkId.WIFI -> wifi.takeoverSession()
            LinkId.BLE -> ble.takeoverMotion()
            LinkId.USB -> journal.record("link", "TransferRefused", state = "usb is not an app control channel")
        }
    }

    private fun wifiSnapshot(nowMs: Long): LinkSnapshot {
        val s = wifi.state.value
        val connected = s.connection == "CONNECTED"
        val age = if (s.receivedAt > 0) nowMs - s.receivedAt else Long.MAX_VALUE
        val fresh = age in 0..TELEMETRY_FRESH_MS
        return LinkSnapshot(
            link = LinkId.WIFI,
            connected = connected,
            authenticated = connected,
            // Ownership is only ever claimed from an acknowledged TAKEOVER, and it is cleared
            // on STOP, RELEASE and every disconnect, so it is a fact rather than an inference.
            ownsSession = connected && fresh && s.motionOwned && s.owner == "WIFI" && s.ownerSession == s.session,
            rttMs = s.roundTripMs,
            ackTimeouts = if (s.error.startsWith("CONTROL_ACK") || s.error.endsWith("ACK_TIMEOUT")) 1 else 0,
            recentFailures = if (s.reconnectAttempts > 0) 1 else 0,
            telemetryAtMs = s.receivedAt.takeIf { connected && it > 0 && fresh },
            motionReady = connected && fresh && s.enabled && !s.fault && s.stopCounter != null,
            linkFault = s.fault,
        )
    }

    private fun bleSnapshot(nowMs: Long): LinkSnapshot {
        val s = ble.state.value
        val connected = s.connection == "CONNECTED"
        val observed = ble.controlObservedAtMs
        val age = if (observed > 0) nowMs - observed else Long.MAX_VALUE
        val fresh = connected && age in 0..TELEMETRY_FRESH_MS
        return LinkSnapshot(
            link = LinkId.BLE,
            connected = connected,
            // A connected GATT link has already completed the SESSION/authentication handshake.
            authenticated = connected,
            ownsSession = fresh && s.motionOwned && s.telemetry?.source == 1 && s.telemetry?.ownerSession == s.telemetry?.session,
            rttMs = null,
            ackTimeouts = if (s.error == "CONTROL_SESSION_LOST" || s.motionResult.endsWith("_INVALID_REPLY")) 1 else 0,
            recentFailures = if (s.error == "CONTROL_SESSION_LOST") 1 else 0,
            telemetryAtMs = observed.takeIf { it > 0 && fresh },
            motionReady = fresh && s.telemetry?.enabled == true && s.telemetry?.fault == false && s.telemetry?.stopCounter != null,
            linkFault = s.telemetry?.fault == true,
        )
    }

    /**
     * The ESP's own owner field, taken from whichever link reported it most recently. That is a fact
     * about the controller, not an inference from what this app asked for.
     */
    private fun espOwnership(nowMs: Long): EspOwnership {
        val wifiState = wifi.state.value
        val bleState = ble.state.value
        val wifiAt = wifiState.receivedAt
        val bleAt = ble.controlObservedAtMs
        // A disconnected transport may retain its last timestamp briefly.
        // Only a live link may report current ESP ownership.
        val wifiFresh = wifiState.connection == "CONNECTED" && wifiAt > 0 &&
            nowMs - wifiAt in 0..TELEMETRY_FRESH_MS
        val bleFresh = bleState.connection == "CONNECTED" && bleState.telemetry != null && bleAt > 0 &&
            nowMs - bleAt in 0..TELEMETRY_FRESH_MS
        return when {
            wifiFresh && (!bleFresh || wifiAt >= bleAt) -> when (wifiState.owner) {
                "WIFI" -> EspOwnership.Held(LinkId.WIFI, wifiState.ownerSession)
                "BLE" -> EspOwnership.Held(LinkId.BLE, wifiState.ownerSession)
                "USB" -> EspOwnership.Held(LinkId.USB, wifiState.ownerSession)
                "NONE" -> EspOwnership.None
                else -> EspOwnership.Unknown
            }
            bleFresh -> when (bleState.telemetry?.source) {
                1 -> EspOwnership.Held(LinkId.BLE, bleState.telemetry?.ownerSession)
                2 -> EspOwnership.Held(LinkId.WIFI, bleState.telemetry?.ownerSession)
                3 -> EspOwnership.Held(LinkId.USB, bleState.telemetry?.ownerSession)
                else -> EspOwnership.None
            }
            // No fresh telemetry from either link: nothing about ownership may be asserted, and an
            // unknown state is never treated as proof that the old session has gone.
            else -> EspOwnership.Unknown
        }
    }

    private fun identity(snapshots: List<LinkSnapshot>): String {
        val wifiState = wifi.state.value
        val bleState = ble.state.value
        val wifiFresh = snapshots.any { it.link == LinkId.WIFI && it.telemetryAtMs != null }
        val bleFresh = snapshots.any { it.link == LinkId.BLE && it.telemetryAtMs != null }
        // Both transports report the same ESP boot id. Firmware strings are UI metadata and
        // can differ in formatting; comparing those strings caused false identity conflicts.
        val wifiIdentity = "ESP|${wifiState.boot}"
        val bleIdentity = "ESP|${bleState.telemetry?.boot}"
        if (wifiFresh && bleFresh && wifiState.boot != bleState.telemetry?.boot)
            return "IDENTITY_CONFLICT"
        return when {
            wifiFresh && (!bleFresh || wifiState.receivedAt >= bleState.receivedAt) -> wifiIdentity
            bleFresh -> bleIdentity
            else -> lastIdentity
        }.also { lastIdentity = it }
    }

    private var lastIdentity = "UNKNOWN"

    private fun reportedStopCounter(nowMs: Long): Long? {
        if (controlMode == EspControlMode.USB_ONLY) return usb.state.value.stopCounter
        val w = wifi.state.value; val b = ble.state.value
        // A disconnected link cannot supersede the current STOP counter from the other transport.
        val wf = w.connection == "CONNECTED" && w.receivedAt > 0 &&
            nowMs - w.receivedAt in 0..TELEMETRY_FRESH_MS
        val bf = b.connection == "CONNECTED" && b.telemetry != null && b.receivedAt > 0 &&
            nowMs - b.receivedAt in 0..TELEMETRY_FRESH_MS
        return if (wf && (!bf || w.receivedAt >= b.receivedAt)) w.stopCounter
            else if (bf) b.telemetry?.stopCounter else null
    }

    private fun worldStopLatched(): Boolean = stopLatch?.invoke() ?: false

    /** Supplied by the view model: the Runtime's STOP latch, never re-derived here. */
    var stopLatch: (() -> Boolean)? = null

    private fun publish(tick: Tick, output: DualLinkCoordinator.Output? = null) {
        val wifiSnapshot = tick.snapshots.firstOrNull { it.link == LinkId.WIFI }
        val bleSnapshot = tick.snapshots.firstOrNull { it.link == LinkId.BLE }
        val decision = output?.decision
        val next = View(
            preference = coordinator.preference.name,
            mode = controlMode.name,
            selected = decision?.selected?.name ?: "NONE",
            active = coordinator.activeLink?.name ?: "NONE",
            espOwner = when (val o = tick.espOwner) {
                is EspOwnership.Held -> o.link.name
                EspOwnership.None -> "NONE"
                EspOwnership.Unknown -> "UNKNOWN"
            },
            handoff = coordinator.handoffState.name,
            reason = output?.reason ?: coordinator.lastRefusalReason ?: "",
            holding = holding,
            holdOwner = ownership.owner,
            transfer = (output?.action as? ControlAction.Transfer)?.link?.name,
            wifiConnected = wifiSnapshot?.connected == true,
            bleConnected = bleSnapshot?.connected == true,
            wifiFresh = wifiSnapshot?.telemetryAtMs != null,
            bleFresh = bleSnapshot?.telemetryAtMs != null,
            wifiRtt = wifiSnapshot?.rttMs,
            bleRtt = bleSnapshot?.rttMs,
            wifiScore = decision?.scores?.firstOrNull { it.link == LinkId.WIFI }?.score ?: 0,
            bleScore = decision?.scores?.firstOrNull { it.link == LinkId.BLE }?.score ?: 0,
            wifiReasons = decision?.scores?.firstOrNull { it.link == LinkId.WIFI }?.reasons ?: emptyList(),
            bleReasons = decision?.scores?.firstOrNull { it.link == LinkId.BLE }?.reasons ?: emptyList(),
            handoffs = handoffs,
            lastHandoff = lastHandoff,
            foreignOwner = tick.foreignOwner,
            stopPending = output?.stopPending ?: lastStopPending,
        )
        mutable.value = next
        // 取证用的一行判定：只有选中链路或偏好真的变化时才落 logcat，避免每 tick 刷屏。
        val stamp = "${next.mode}|${next.preference}|${next.selected}|${next.fallbackLabel()}"
        if (stamp != lastLoggedDecision) {
            lastLoggedDecision = stamp
            android.util.Log.i("MiBotLink",
                "mode=${next.mode} pref=${next.preference} selected=${next.selected} active=${next.active}" +
                    " owner=${next.espOwner} wifi=${next.wifiConnected}/${next.wifiFresh}/${next.wifiScore}" +
                    " ble=${next.bleConnected}/${next.bleFresh}/${next.bleScore} reason=${next.reason}")
        }
    }

    private fun View.fallbackLabel(): String =
        if (reason.contains("首选") || reason.contains("fallback")) "FALLBACK" else ""

    private var lastLoggedDecision = ""

    private fun describe(intent: MotionIntent): String = when (intent) {
        is MotionIntent.Drive -> "drive ${intent.left}/${intent.right}"
        is MotionIntent.SingleWheel -> "wheel ${intent.wheel} ${intent.pwm}"
    }

    private companion object {
        const val TICK_HOLDING_MS = 60L
        /**
         * Idle cadence. It deliberately may exceed [STALL_LIMIT_MS]: a gap only means a stalled
         * press, and a press always resets the baseline and ticks immediately when it starts. A
         * 400 ms idle interval with scheduler jitter sat right against the 500 ms limit.
         */
        const val TICK_IDLE_MS = 1_000L
        const val TRANSFER_INTERVAL_MS = 150L
        const val ARM_INTERVAL_MS = 250L
        /** A tick gap beyond this means the app was not running the press: the intent is void. */
        const val STALL_LIMIT_MS = 500L
        const val TELEMETRY_FRESH_MS = 2_000L
    }
}
