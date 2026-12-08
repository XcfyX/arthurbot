package dev.mibot.host.dev

import dev.mibot.host.HostBridge
import dev.mibot.host.HostIdentity
import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.BodyTelemetry
import dev.mibot.host.protocol.BrainTelemetry
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.EspTelemetry
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.HostProtocol
import dev.mibot.host.protocol.InteractionTelemetry
import dev.mibot.host.protocol.PerceptionTelemetry
import dev.mibot.host.protocol.PhoneTelemetryView
import dev.mibot.host.protocol.PoseView
import dev.mibot.host.protocol.SafetyTelemetry
import dev.mibot.host.protocol.SystemTelemetry
import dev.mibot.host.protocol.TaskTelemetry
import dev.mibot.host.protocol.TelemetryFrame
import java.util.concurrent.atomic.AtomicLong

/**
 * A stand-in robot for developing a console against the real server.
 *
 * Only the robot is fake: the HTTP routes, pairing, driver arbitration, telemetry push and command
 * acknowledgement are the production ones, so a console that works here talks the same wire protocol
 * as one that works against a Mi9.
 *
 * Every value it reports is marked for what it is — `simulated` on the pose, `SOFTWARE_SIM` on the
 * frame, `source = "dev-harness"` on the blocks it invents. A console must never be able to mistake
 * this for a real robot, because the whole point of the flag is that the mistake is impossible.
 *
 * Motion is modelled, not driven: a HOLD integrates a position so a console can see something move,
 * and STOP drops it to zero.
 */
class DevHarnessBridge : HostBridge {

    private val startedAtMs = System.currentTimeMillis()

    /** Monotonic origin for the model clock, kept separate from the wall-clock [startedAtMs]. */
    private val startedAtMonoMs = System.nanoTime() / 1_000_000
    private val seq = AtomicLong()
    private val events = ArrayDeque<HostEventView>()

    /** Model state. Guarded by [lock] because HTTP threads and the ticker both touch it. */
    private val lock = Any()
    private var xM = 0.0
    private var yM = 0.0
    private var headingRad = 0.0
    private var left = 0
    private var right = 0
    private var lastIntegrationAtMs = System.nanoTime() / 1_000_000
    private var motionState = "STOPPED"
    private var armed = false
    private var stopLatch = false
    private var stopCounter = 0L
    private var lastAction: String? = null
    private var lastActionResult: String? = null
    private var resultSequence = 0L

    override fun nowMs(): Long = System.nanoTime() / 1_000_000

    override fun identity() = HostIdentity(appVersion = "dev-harness", buildSha = "UNKNOWN", bootMs = startedAtMs)

    override fun telemetry(): TelemetryFrame {
        val now = nowMs()
        val snapshot: TelemetryFrame
        synchronized(lock) {
            integrate(now)
            snapshot = TelemetryFrame(
                atMs = now,
                // Nothing here is measured, so the frame says so instead of implying PHYSICAL.
                provenance = TelemetryFrame.PROVENANCE_SIM,
                // Uptime must be measured against the same clock it is reported on; mixing the
                // monotonic now() with a wall-clock origin produced a negative uptime.
                system = SystemTelemetry("READY", (now - startedAtMonoMs).coerceAtLeast(0), "dev-harness", "UNKNOWN", "dev-harness"),
                phone = PhoneTelemetryView(
                    batteryPercent = null, charging = null, batteryTemperatureC = null,
                    networkAvailable = true, processPssMb = null, processCpuPercent = null,
                    thermalStatus = null, ageMs = null, fresh = true, source = "dev-harness",
                ),
                brain = BrainTelemetry("IDLE", "dev-harness", null, null, null, null, "dev-harness"),
                interaction = InteractionTelemetry("IDLE", false, "", ""),
                task = TaskTelemetry(null, null, lastAction, lastActionResult, resultSequence, false),
                perception = PerceptionTelemetry(
                    cameraAvailable = false, cameraRunning = false, cameraHealthy = null,
                    frameAgeMs = null, fresh = false, frameId = null, personVisible = null,
                    personCount = null, objects = null, latencyMs = null, source = null,
                ),
                body = BodyTelemetry(
                    bodyType = "MOCK",
                    connected = true,
                    motionState = motionState,
                    obstacleBlocked = false,
                    robotBatteryPercent = null,
                    // simulated = true is the honest answer: this pose is integrated by the harness.
                    pose = PoseView(xM, yM, headingRad, simulated = true),
                    source = "dev-harness",
                ),
                esp = EspTelemetry(
                    connection = "SIMULATED",
                    fresh = true,
                    ageMs = 0,
                    // No transport exists in the harness; claiming WIFI or BLE would be invented data.
                    link = null,
                    firmware = "dev-harness",
                    ip = null,
                    owner = "NONE",
                    ownerSession = null,
                    enabled = true,
                    armed = armed,
                    fault = false,
                    watchdogExpired = false,
                    manualPwmMode = true,
                    manualPwmCeiling = HostProtocol.MAX_MAGNITUDE,
                    pwm = listOf(left, left, right, right),
                    // Counters are derived from the model, so they are simulated, not encoder readings.
                    counts = listOf((xM * 1000).toLong(), (xM * 1000).toLong(), (xM * 1000).toLong(), (xM * 1000).toLong()),
                    stopCounter = stopCounter,
                    rttMs = null,
                    source = "dev-harness",
                ),
                safety = SafetyTelemetry(stopLatch, stopConfirmed = true, motionEpoch = stopCounter, lastDenial = null),
                driver = DriverTelemetry(false, null, null, 0, HostProtocol.MAX_MAGNITUDE,
                    HostProtocol.DRIVER_HOLD_TIMEOUT_MS, HostProtocol.DRIVER_RENEW_INTERVAL_MS),
            )
        }
        return snapshot
    }

    override fun recentEvents(limit: Int): List<HostEventView> = synchronized(lock) { events.takeLast(limit) }

    override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) {
        val outcome = synchronized(lock) {
            when (command) {
                is HostCommand.Hold -> {
                    left = command.left
                    right = command.right
                    armed = true
                    motionState = if (command.left != 0 || command.right != 0) "MOVING" else "STOPPED"
                    lastIntegrationAtMs = nowMs()
                    record("remote", "Hold", "left=${command.left} right=${command.right}")
                    CommandOutcome(AckStatus.DONE, "model press accepted")
                }
                HostCommand.Release -> {
                    left = 0; right = 0; motionState = "STOPPED"
                    record("remote", "Release")
                    CommandOutcome(AckStatus.DONE, "model press released")
                }
                HostCommand.Stop -> {
                    left = 0; right = 0; motionState = "STOPPED"
                    stopLatch = true; stopCounter++
                    lastActionResult = "SUCCESS"; resultSequence++
                    record("safety", "Stop", result = "STOPPED")
                    CommandOutcome(AckStatus.DONE, "model stop applied")
                }
                HostCommand.EmergencyStop -> {
                    left = 0; right = 0; motionState = "STOPPED"
                    stopLatch = true; stopCounter++
                    lastActionResult = "SUCCESS"; resultSequence++
                    record("safety", "EmergencyStop", result = "STOPPED")
                    CommandOutcome(AckStatus.DONE, "model emergency stop applied")
                }
                HostCommand.ClearStop -> {
                    // Explicit release only; the harness model never ARM's here.
                    stopLatch = false
                    record("safety", "ClearStop", result = "STOPCLEARED")
                    CommandOutcome(AckStatus.DONE, "model stop latch cleared; arm remains explicit")
                }
                is HostCommand.Action -> {
                    // The harness deliberately does not interpret RobotAction: it reports that it would
                    // forward it, so a console cannot mistake a harness ACK for a real action result.
                    lastAction = "ACTION"; lastActionResult = "ACCEPTED"; resultSequence++
                    record("remote", "Action", state = command.json.take(120))
                    CommandOutcome(AckStatus.ACCEPTED, "harness does not execute actions; resultSequence advanced only")
                }
                is HostCommand.Text -> {
                    lastAction = "TEXT"; lastActionResult = "ACCEPTED"; resultSequence++
                    record("remote", "Text", state = command.text.take(120))
                    CommandOutcome(AckStatus.ACCEPTED, "harness does not run the brain")
                }
                is HostCommand.Function -> {
                    record("remote", "Function", state = command.name)
                    // Fail loudly rather than pretending a capability exists here.
                    CommandOutcome(AckStatus.UNSUPPORTED, "the dev harness has no ${command.name} capability")
                }
            }
        }
        respond(outcome)
    }

    /** Straight-line integration only: a console needs to see motion, not a physics model. */
    private fun integrate(now: Long) {
        val dtSeconds = ((now - lastIntegrationAtMs).coerceAtLeast(0)) / 1000.0
        lastIntegrationAtMs = now
        if (left == 0 && right == 0) return
        // Step pads are PWM-like magnitudes; this scale is arbitrary and only for visible movement.
        val perSideM = left * dtSeconds * 0.001
        val rightM = right * dtSeconds * 0.001
        val forward = (perSideM + rightM) / 2
        val turn = (rightM - perSideM) / 2
        xM += forward * kotlin.math.cos(headingRad)
        yM += forward * kotlin.math.sin(headingRad)
        headingRad += turn
    }

    private fun record(module: String, event: String, state: String? = null, result: String? = null) {
        events.addLast(HostEventView(System.currentTimeMillis(), module, event, state, null, result, null))
        while (events.size > HostProtocol.EVENTS_REPLAY_LIMIT) events.removeFirst()
    }
}
