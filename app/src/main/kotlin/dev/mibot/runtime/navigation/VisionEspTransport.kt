package dev.mibot.runtime.navigation

import android.content.Context
import android.os.SystemClock
import dev.mibot.runtime.esp.DualLinkController
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.esp.StopCallerTag
import dev.mibot.runtime.esp.ble.EspBleClient
import dev.mibot.runtime.usb.UsbEspClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Thin vision adapter for the merged dual-link controller (#275).
 * The ESP is the only motor executor; this class never speaks BLE GATT itself.
 */
internal class VisionEspTransport(
    context: Context,
    scope: CoroutineScope,
    private val wifi: EspWifiClient,
    private val ble: EspBleClient,
    private val usb: UsbEspClient,
    private val links: DualLinkController,
) {
    data class State(
        val mode: String,
        val boot: Long?,
        val stopCounter: Long?,
        val connected: Boolean,
        val ready: Boolean,
        val fault: Boolean,
        val armed: Boolean,
        val holding: Boolean,
        val foreignOwner: Boolean,
        val stopped: Boolean,
        val identityConflict: Boolean,
        /** C1 random firmware bootId; the WP-C2 reconciliation identity (null when not reported). */
        val firmwareBootId: Long? = null,
    )

    data class Odometry(
        val payload: JSONObject,
        val sampledAtMs: Long,
        val readAtMs: Long,
        val source: String,
        /** Native ESP uint32 monotonic tick; never interpreted as Android time. */
        val espSampledAtMs: Long,
        val boot: Long,
        val originId: Long,
        val conservativeAgeMs: Long,
    )

    private val sampleSequence = VisionOdomSequence()
    private val pending = context.getSharedPreferences("mibot_vision_navigation_goal", 0)
    private val recoveryMutable = MutableStateFlow("")
    val recoveryStatus = recoveryMutable.asStateFlow()

    init {
        // Reconnects query the original task ID. No old TASKCHUNK, MOVE or ROT is resent.
        scope.launch {
            combine(
                wifi.state.map { it.connection + ":" + it.boot },
                ble.state.map { it.connection + ":" + (it.telemetry?.boot ?: 0L) },
                usb.state.map { it.connection + ":" + it.boot },
                links.view.map { it.mode },
            ) { w, b, u, mode -> "$w|$b|$u|$mode" }.distinctUntilChanged().collect {
                val id = pendingGoalId()
                if (id <= 0 || !snapshot().connected) return@collect
                val response = readGoalById(id)
                recoveryMutable.value = when {
                    response == null -> "任务 $id：连接恢复，但 ESP 执行状态仍未知"
                    response.optBoolean("found", false) &&
                        response.optString("state") == "FINISHED" -> {
                        completeGoal(id)
                        "任务 $id：ESP 确认结束，未重复执行"
                    }
                    response.optBoolean("found", false) ->
                        "任务 $id：ESP 已存在，状态 " + response.optString("state")
                    else -> "任务 $id：ESP 未找到；不会自动重复提交"
                }
            }
        }
    }

    /** All ownership/STOP/boot decisions are delegated to the shared link layer. */
    fun snapshot(): State {
        val s = links.navigationTaskStatus()
        val view = links.view.value
        return State(
            mode = s.mode.name, boot = s.boot, stopCounter = s.stopCounter,
            connected = s.available, ready = s.readyToSubmit,
            fault = s.fault, armed = s.armed, holding = s.holding,
            foreignOwner = view.foreignOwner, stopped = s.stopAcknowledged,
            identityConflict = s.reason == "ESP_BOOT_CONFLICT",
            firmwareBootId = s.firmwareBootId,
        )
    }

    /**
     * Delegates source choice, boot/origin and both transport clocks to #267.
     * AUTO_BLE reads Wi-Fi first; strict modes never cross transports.
     * A conservative sample age above 450ms yields no navigable position.
     */
    suspend fun readOdometry(): Odometry? {
        val sample = links.readNavigationOdometry(450L) ?: return null
        val now = SystemClock.elapsedRealtime()
        val status = links.navigationTaskStatus()
        val origin = sample.originId ?: return null
        val sampleTime = VisionOdomTiming.sampleLowerBound(
            sample.receivedAtMs, sample.conservativeAgeMs, now) ?: return null
        // BLE Notify omits the HTTP-only frame/absolute fields, but shares the
        // identity/timing contract. Validate the envelope, not its transport.
        if (!status.available || status.boot != sample.boot ||
            sample.sampledAtMs !in 1L..0xffffffffL ||
            !sample.raw.optBoolean("valid") ||
            sample.raw.optLong("boot", -1L) != sample.boot ||
            sample.raw.optLong("originId", -1L) != origin ||
            sample.raw.optLong("sampledAtMs", -1L) != sample.sampledAtMs ||
            sample.raw.optLong("at", -1L) != sample.espAtMs ||
            (sample.raw.has("frame") && sample.raw.optString("frame") != "LOCAL_RESET") ||
            (sample.raw.has("absolute") && sample.raw.optBoolean("absolute", true)) ||
            !sampleSequence.accept(sample.boot, origin, sample.sampledAtMs)) return null
        return Odometry(sample.raw, sampleTime, sample.receivedAtMs, sample.transport,
            sample.sampledAtMs, sample.boot, origin, sample.conservativeAgeMs)
    }

    suspend fun readImu(): JSONObject? = links.readNavigationImu(500L)?.raw

    suspend fun readGoal(): JSONObject? {
        val boot = snapshot().boot ?: return null
        return links.queryFiniteGoal(boot)
    }

    suspend fun readGoalById(id: Int): JSONObject? {
        val boot = snapshot().boot ?: return null
        return if (id > 0) links.queryFiniteGoalById(id, boot) else null
    }

    /**
     * Persist before submission, then send ONCE via #267's typed response API.
     * There is no return-string guessing or retry on missing BLE/HTTP ACK.
     */
    suspend fun sendGoalOnce(id: Int, command: String): EspTaskSubmission {
        val preflight = links.navigationTaskStatus()
        if (id <= 0 || pendingGoalId() > 0 || !preflight.readyToSubmit ||
            preflight.boot == null)
            return EspTaskSubmission(EspTaskSubmissionState.REJECTED, id,
                preflight.boot, preflight.taskLink ?: "NONE", "NOT_READY_OR_PENDING")
        if (!pending.edit().putInt("id", id).putLong("boot", preflight.boot)
                .putLong("startedMs", SystemClock.elapsedRealtime()).commit())
            return EspTaskSubmission(EspTaskSubmissionState.REJECTED, id,
                preflight.boot, preflight.taskLink ?: "NONE", "PERSIST_FAILED")
        return links.submitFiniteGoal(command, preflight.boot)
    }

    fun pendingGoalId(): Int = pending.getInt("id", 0)

    suspend fun reconcilePending(): Boolean {
        val id = pendingGoalId()
        if (id <= 0) return true
        val storedBoot = pending.getLong("boot", -1L)
        val currentBoot = snapshot().boot
        // Only the ESP boot that accepted the submission can still hold that task. A different
        // boot means the reboot dropped it; an unknown boot (offline) cannot prove that yet.
        val result = if (currentBoot != null && currentBoot == storedBoot) readGoalById(id) else null
        val clear = VisionPendingReconcile.shouldClear(
            storedBoot = storedBoot,
            currentBoot = currentBoot,
            goalFound = result?.optBoolean("found", false),
            goalState = result?.optString("state"),
            startedMs = pending.getLong("startedMs", 0L),
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (!clear) return false
        completeGoal(id)
        return true
    }

    fun completeGoal(id: Int) {
        if (id > 0 && pendingGoalId() == id)
            pending.edit().remove("id").remove("boot").remove("startedMs").apply()
    }

    /**
     * STOP is global on the ESP, but transport selection still obeys the user's
     * strict mode. An explicitly requested global safety STOP may use both
     * links even if the operator changed modes during an in-flight goal.
     * No regular finite goal or sensor read is ever rerouted this way.
     */
    fun goalEvidence(): ExploreGoalEvidence {
        val status = links.navigationTaskStatus()
        return ExploreGoalEvidence(
            bootId = status.firmwareBootId,
            stopCounter = status.stopCounter,
            activeGoalId = status.activeGoalId,
            lastFinishedGoalId = status.lastFinishedGoalId,
            lastGoalSuccess = status.lastGoalSuccess,
            lastGoalReason = status.lastGoalReason,
            lastStopPath = status.lastStopPath,
            lastStopOrigin = status.lastStopOrigin,
            lastStopDetail = status.lastStopDetail,
            estopLatched = status.estopLatched,
        )
    }

    fun stop(callerTag: StopCallerTag, explicitGlobalStop: Boolean = false) {
        if (explicitGlobalStop || links.view.value.mode == "USB_ONLY") usb.stop(callerTag)
        val targets = VisionStopPolicy.targets(
            links.view.value.mode,
            ble.state.value.connection == "CONNECTED",
            wifi.state.value.connection == "CONNECTED",
            explicitGlobalStop = explicitGlobalStop,
        )
        if (VisionStopPolicy.Link.BLE in targets) ble.stop(callerTag)
        if (VisionStopPolicy.Link.WIFI in targets) wifi.stop(callerTag)
    }
}

/**
 * Pure decision for a persisted finite-goal record, kept out of the transport so a restart
 * scenario is testable without an ESP. [shouldClear] true means the record is stale and may be
 * dropped without resubmitting; false means it still owns the "query, never replay" fence.
 *
 * The old code returned false whenever the ESP boot differed from the stored boot, but nothing
 * ever cleared the record, so one ESP restart blocked every later navigation start forever. A
 * rebooted ESP cannot still be executing a goal submitted under its previous boot.
 */
internal object VisionPendingReconcile {
    fun shouldClear(
        storedBoot: Long,
        currentBoot: Long?,
        goalFound: Boolean?,
        goalState: String?,
        startedMs: Long,
        nowMs: Long,
    ): Boolean {
        // Offline/unknown boot: the old goal may still be live on the chassis, so keep waiting.
        if (currentBoot == null) return false
        // The submission belonged to a previous ESP boot, which no longer holds that task.
        if (currentBoot != storedBoot) return true
        // The query failed: state is still unknown, so the fence must remain.
        if (goalFound == null) return false
        if (goalFound) return goalState == "FINISHED"
        // Not found on the same boot. A submission written by an earlier phone boot can no longer
        // be in flight (elapsedRealtime reset), so its negative result is final immediately.
        return startedMs > nowMs || nowMs - startedMs >= 2_000L
    }
}
