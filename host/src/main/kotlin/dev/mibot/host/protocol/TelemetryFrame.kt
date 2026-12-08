package dev.mibot.host.protocol

import com.google.gson.JsonObject

/**
 * One telemetry snapshot, projected from the app's existing state.
 *
 * Honesty rules encoded in the shape itself:
 * - A `null` field means UNKNOWN. It is never replaced by 0, by a mock value, or by the previous
 *   sample. Consumers must render unknown as unknown.
 * - Every subsystem that can go stale carries `ageMs` (relative to [atMs]) and an explicit `fresh`
 *   flag, so a frozen last value can be told apart from a live one.
 * - Field names carry units (`ageMs`, `xM`, `headingRad`, `batteryTemperatureC`, ...).
 */
data class TelemetryFrame(
    val atMs: Long,
    val system: SystemTelemetry,
    val phone: PhoneTelemetryView,
    val brain: BrainTelemetry,
    val interaction: InteractionTelemetry,
    val task: TaskTelemetry,
    val perception: PerceptionTelemetry,
    val body: BodyTelemetry,
    val esp: EspTelemetry,
    val safety: SafetyTelemetry,
    val driver: DriverTelemetry,
    /**
     * Provenance of the physical readings in this frame: `PHYSICAL`, `HIL` or `SOFTWARE_SIM`
     * (`docs/hil/HIL_CONTRACT.md` §1).
     *
     * Deliberately frame-level rather than per-block: the mode belongs to the rig, and two
     * independently-set copies could disagree. `null` means the host cannot tell — which is the
     * truthful answer while the firmware's `hil` flag is not surfaced by the Wi-Fi status parser.
     * A consumer that sees `null` must show "unknown", not assume `PHYSICAL`.
     */
    val provenance: String? = null,
    /** Read-only ESP /api/robot, /api/trajectory and /api/power/history facts. */
    val robotDetail: JsonObject? = null,
) {
    companion object {
        const val PROVENANCE_PHYSICAL = "PHYSICAL"
        const val PROVENANCE_HIL = "HIL"
        const val PROVENANCE_SIM = "SOFTWARE_SIM"
        /** A frame where nothing is known yet. Used before the first real sample, never as filler. */
        fun unknown(atMs: Long, driver: DriverTelemetry) = TelemetryFrame(
            atMs = atMs,
            system = SystemTelemetry("BOOT", 0, "UNKNOWN", "UNKNOWN"),
            phone = PhoneTelemetryView(null, null, null, null, null, null, null, null, false),
            brain = BrainTelemetry("IDLE", null, null, null, null, null),
            interaction = InteractionTelemetry("IDLE", false, "", ""),
            task = TaskTelemetry(null, null, null, null, 0, false),
            perception = PerceptionTelemetry(null, false, null, null, false, null, null, null, null, null, null),
            body = BodyTelemetry("MOCK", false, "STOPPED", false, null, null),
            esp = EspTelemetry(
                connection = "DISCONNECTED", fresh = false, ageMs = null, link = null, firmware = null,
                ip = null, owner = null, ownerSession = null, enabled = null, armed = null, fault = null,
                watchdogExpired = null, manualPwmMode = null, manualPwmCeiling = null, pwm = null,
                counts = null, stopCounter = null, rttMs = null, source = null,
            ),
            safety = SafetyTelemetry(false, null, 0, null),
            driver = driver,
        )
    }
}

data class SystemTelemetry(
    val runtimeState: String,
    val uptimeMs: Long,
    val appVersion: String,
    val buildSha: String,
    val source: String = "app",
)

data class PhoneTelemetryView(
    val batteryPercent: Int?,
    val charging: Boolean?,
    val batteryTemperatureC: Double?,
    val networkAvailable: Boolean?,
    val processPssMb: Double?,
    val processCpuPercent: Double?,
    val thermalStatus: Int?,
    val ageMs: Long?,
    val fresh: Boolean,
    val source: String = "android",
)

data class BrainTelemetry(
    val status: String,
    val provider: String?,
    val model: String?,
    val mode: String?,
    val lastLatencyMs: Long?,
    val cloudConfigured: Boolean?,
    val source: String = "app",
)

data class InteractionTelemetry(
    val state: String,
    val userSpeaking: Boolean,
    val lastUserText: String,
    val lastRobotText: String,
)

data class TaskTelemetry(
    val currentTask: String?,
    val currentSkill: String?,
    val lastAction: String?,
    val lastActionResult: String?,
    val resultSequence: Long,
    val autonomous: Boolean,
    /**
     * The Runtime's own detail line for the last result: which step of a multi-step request ran, how
     * many steps a STOP cancelled, or why a step failed. Optional so an older host that never sent it
     * stays readable; `null` means the host reported no detail, never "nothing happened".
     */
    val detail: String? = null,
)

data class PerceptionTelemetry(
    val cameraAvailable: Boolean?,
    val cameraRunning: Boolean,
    val cameraHealthy: Boolean?,
    val frameAgeMs: Long?,
    val fresh: Boolean,
    val frameId: Long?,
    val personVisible: Boolean?,
    val personCount: Int?,
    val objects: List<DetectedObjectView>?,
    val latencyMs: Long?,
    val source: String?,
)

data class DetectedObjectView(
    val className: String,
    val confidence: Double,
    val direction: String,
)

data class BodyTelemetry(
    val bodyType: String,
    val connected: Boolean,
    val motionState: String,
    val obstacleBlocked: Boolean,
    val robotBatteryPercent: Int?,
    val pose: PoseView?,
    val source: String = "app",
)

data class PoseView(
    val xM: Double,
    val yM: Double,
    val headingRad: Double,
    val simulated: Boolean,
)

data class EspTelemetry(
    val connection: String,
    val fresh: Boolean,
    val ageMs: Long?,
    val link: String?,
    val firmware: String?,
    val ip: String?,
    val owner: String?,
    val ownerSession: Long?,
    val enabled: Boolean?,
    val armed: Boolean?,
    val fault: Boolean?,
    val watchdogExpired: Boolean?,
    val manualPwmMode: Boolean?,
    val manualPwmCeiling: Int?,
    val pwm: List<Int>?,
    val counts: List<Long>?,
    val stopCounter: Long?,
    val rttMs: Long?,
    val source: String?,
    /** Only firmware-measured, healthy encoder speeds. Invalid wheels stay null. */
    val measuredCps: List<Double?>? = null,
    val targetCps: List<Double?>? = null,
    /** Actual motor control route, distinct from the latest telemetry sample source. */
    val controlLink: String? = null,
    val bleConnected: Boolean? = null,
    val wifiConnected: Boolean? = null,
)

data class SafetyTelemetry(
    val motionStopLatch: Boolean,
    /** Null means no trustworthy stop evidence yet; it must never default to confirmed. */
    val stopConfirmed: Boolean?,
    val motionEpoch: Long,
    val lastDenial: String?,
)

data class DriverTelemetry(
    val held: Boolean,
    val owner: String?,
    val ownerLabel: String?,
    val sinceMs: Long,
    val maxMagnitude: Int,
    val holdTimeoutMs: Long,
    val renewIntervalMs: Long,
)
