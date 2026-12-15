package dev.mibot.runtime.diagnostics

import dev.mibot.core.body.EspLinkPolicy
import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.BuildConfig
import org.json.JSONObject
import java.io.File

/**
 * Pure diagnostics and event-log exporter extracted from [dev.mibot.runtime.RobotViewModel].
 * No preferences, token, session ticket, user utterance, or model reply is ever exported.
 */
internal object RobotDiagnosticsExporter {

    data class EspDiagnostics(
        val receivedAt: Long,
        val connection: String,
        val firmware: String,
        val boot: Long,
        val owner: String,
        val stopAck: String,
        val statusResult: String,
        val roundTripMs: Long?,
        val reconnectAttempts: Int,
        val autoReconnect: Boolean,
        val error: String,
    )

    data class DiagnosticsSnapshot(
        val capturedAtElapsedMs: Long,
        val world: WorldState,
        val esp: EspDiagnostics,
        val usbStatusName: String,
        val serviceLastProbeName: String,
        val serviceAttempt: Int,
        val serviceErrorCode: String?,
        val localClientEnabled: Boolean,
        val localRequested: Boolean,
        val brainPreparing: Boolean,
        val cameraRequested: Boolean,
        val brainModeName: String,
        val cloudConfigured: Boolean,
        val cloudSelectedModel: String,
        val cloudCallsSinceConfiguration: Int,
        val cloudOutcome: String,
        val cloudLatencyMs: Long?,
        val cloudTotalTokens: Long?,
        val cloudActualProvider: String,
        val cloudActualModel: String?,
        val cloudFallbackReason: String?,
    )

    fun exportEventLogs(filesDir: File, journal: EventJournal): File {
        val file = File(filesDir, "mibot-events.jsonl")
        file.writeText(diagnosticEventLog(journal.events.value))
        return file
    }

    fun exportDiagnostics(filesDir: File, snapshot: DiagnosticsSnapshot): File {
        val state = snapshot.world
        val link = snapshot.esp
        val now = snapshot.capturedAtElapsedMs
        val fresh = link.receivedAt > 0 && now - link.receivedAt in 0..EspLinkPolicy.TELEMETRY_MS
        val report = JSONObject()
            .put("schema", 1)
            .put("capturedAtElapsedMs", now)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("buildSourceSha", BuildConfig.BUILD_SOURCE_SHA)
            .put("runtime", state.system.runtimeState.name)
            .put("bodyType", state.body.bodyType.name)
            .put("physicalMotionEnabled", false)
            .put("brainProvider", state.brain.provider)
            .put("brainStatus", state.brain.status.name)
            .put("model", diagnosticText(state.brain.modelName ?: "UNKNOWN"))
            .put("serviceLastProbe", snapshot.serviceLastProbeName)
            .put("localClientEnabled", snapshot.localClientEnabled)
            .put("localRequested", snapshot.localRequested)
            .put("brainPreparing", snapshot.brainPreparing)
            .put("serviceAttempt", snapshot.serviceAttempt)
            .put("serviceErrorCode", snapshot.serviceErrorCode ?: JSONObject.NULL)
            .put("cameraRequested", snapshot.cameraRequested)
            .put("brainMode", snapshot.brainModeName)
            .put("cloudConfigured", snapshot.cloudConfigured)
            .put("cloudSelectedModel", snapshot.cloudSelectedModel)
            .put("cloudCallsSinceConfiguration", snapshot.cloudCallsSinceConfiguration)
            .put("cloudOutcome", snapshot.cloudOutcome)
            .put("cloudLatencyMs", snapshot.cloudLatencyMs ?: JSONObject.NULL)
            .put("cloudTotalTokens", snapshot.cloudTotalTokens ?: JSONObject.NULL)
            .put("cloudActualProvider", snapshot.cloudActualProvider)
            .put("cloudActualModel", snapshot.cloudActualModel ?: JSONObject.NULL)
            .put("cloudFallbackReason", snapshot.cloudFallbackReason ?: JSONObject.NULL)
            .put("cloudActualCost", "UNKNOWN")
            .put("cameraRunning", state.perception.cameraRunning)
            .put("cameraHealthy", state.perception.cameraHealthy ?: JSONObject.NULL)
            .put("cameraFrameAgeMs", state.perception.lastFrameAtMs?.let { now - it } ?: JSONObject.NULL)
            .put("phoneBatteryPercent", state.phone.batteryPercent ?: JSONObject.NULL)
            .put("espConnection", link.connection)
            .put("espFresh", fresh)
            .put("espFirmware", diagnosticText(link.firmware))
            .put("espBoot", if (fresh) link.boot else JSONObject.NULL)
            .put("espOwner", if (fresh) link.owner else "UNKNOWN")
            .put("espStopAck", link.stopAck)
            .put("espStatusResult", link.statusResult)
            .put("espAckRoundTripMs", link.roundTripMs ?: JSONObject.NULL)
            .put("espReconnectAttempts", link.reconnectAttempts)
            .put("espAutoReconnect", link.autoReconnect)
            .put("espError", link.error)
            .put("usbStatus", snapshot.usbStatusName)
            .put("bleDirect", "NOT_CONFIGURED")
            .put("deviceAcceptance", "PENDING")
        val file = File(filesDir, "control-center-diagnostics.json")
        file.writeText(report.toString(2))
        return file
    }
}
