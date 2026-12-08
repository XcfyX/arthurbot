package dev.mibot.runtime.remote

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.control.RobotActionJson
import dev.mibot.core.link.MotionIntent
import dev.mibot.core.state.FaceExpression
import dev.mibot.host.HostBridge
import dev.mibot.host.HostIdentity
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.BodyTelemetry
import dev.mibot.host.protocol.BrainTelemetry
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DetectedObjectView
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
import dev.mibot.runtime.BuildConfig
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.REMOTE_OWNER
import kotlinx.coroutines.launch

/**
 * Projects the app's existing state onto `MIBOT-REMOTE/1` and routes remote commands back into the
 * entry points the on-device controls already use.
 *
 * Two properties are deliberate and load-bearing:
 *
 * 1. **No second motor path.** `HOLD`/`RELEASE` call the same `DualLinkController` methods the manual
 *    pad calls, and `STOP` calls the same `RobotViewModel.stop()` the on-screen STOP calls. This class
 *    never touches a transport, a PWM value or a lease.
 * 2. **No invented data.** Every field is taken from an existing observation, and anything the app has
 *    not observed is reported as `null`. `pose.simulated` is passed through untouched so a console can
 *    label mock motion as mock.
 *
 * All commands are marshalled onto the main thread, because the view model and the link clients are
 * main-thread affine; a network thread must never mutate them.
 */
class AppHostBridge(private val model: RobotViewModel) : HostBridge {

    private val main = Handler(Looper.getMainLooper())
    private val hostStartedAt = SystemClock.elapsedRealtime()
    // The HostServer authenticates each pairing-issued camera credential before calling the bridge;
    // no process-wide camera secret exists any more.
    private val cameraPreviewHttp = dev.mibot.runtime.perception.CameraPreviewHttp(
        { _ -> true }, model::cameraPreview,
        onUnavailable = { model.ensureRemoteCamera(); Unit })
    override fun cameraRead(bearerToken: String, jpeg: Boolean) = cameraPreviewHttp.read(bearerToken, jpeg)
    override fun cameraStream(bearerToken: String, output: java.io.OutputStream, active: () -> Boolean) =
        cameraPreviewHttp.stream(bearerToken, output, active)

    /**
     * Remote gimbal FUNCTIONs reuse the entry points the on-device card uses
     * (`rotateGimbal` / `recenterGimbal` / `setGimbalChannel`), so the remote path adds no second
     * gimbal command path and still passes the software yaw limits. The router validates params
     * itself and answers a concrete reason instead of pretending a refused turn happened.
     */
    private val gimbalRouter = GimbalFunctionRouter(object : GimbalFunctionRouter.GimbalOps {
        override val stateName: String get() = model.gimbalState.value.name
        override val ready: Boolean get() = model.gimbalReady
        override val modeName: String get() = model.gimbalChannel.value.name
        override val yawDeg: Double get() = model.gimbalYawDeg.value
        override fun rotate(
            deg: Float,
            clockwise: Boolean,
            channel: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel?,
        ) = model.rotateGimbal(deg, clockwise, channel ?: model.gimbalChannel.value)
        override fun recenter() = model.recenterGimbal()
        override fun setMode(
            channel: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel,
        ): Boolean {
            model.setGimbalChannel(channel)
            return true
        }
    })

    override fun remoteViewerCredential(viewerId: String, publicJwk: String): String? {
        val config = model.cloudGateway.savedConfig() ?: return null
        // A paired Host token was approved on Mi9; issue signal + control for the same viewer.
        val certificate = model.cloudGateway.createViewerCertificate(viewerId, publicJwk, allowControl = true)
            ?: return null
        return org.json.JSONObject().put("endpoint", config.endpoint)
            .put("deviceId", config.deviceId).put("certificate", certificate).toString()
    }

    /**
     * True only while *this* host's remote surface holds the press.
     *
     * Read from `DualLinkController` rather than kept in a field here. A local copy went stale the
     * moment the press ended anywhere else — a stall, a STOP, or the operator's pad — and a stale
     * `true` made a later `RELEASE` answer DONE for a press that no longer existed.
     */
    private fun remotePressLive(): Boolean =
        model.links.view.value.holding && model.links.view.value.holdOwner == REMOTE_OWNER

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    /**
     * B5e-18: the Host advertises and enforces the same manual ceiling the selected body link
     * reports. Unknown/unconnected still falls back to the protocol hard bound (255); it never
     * raises the firmware's own 255/PWM safety limit.
     */
    override fun maxMagnitude(): Int {
        val view = model.links.view.value
        val wheel = dev.mibot.runtime.esp.WheelModeLink.resolve(
            view.active, model.esp.state.value, view.wifiFresh, model.espBle.state.value)
        return wheel.manualPwmCeiling.coerceIn(1, HostProtocol.MAX_MAGNITUDE)
    }

    override fun identity() = HostIdentity(
        appVersion = BuildConfig.VERSION_NAME,
        buildSha = BuildConfig.BUILD_SOURCE_SHA,
        bootMs = hostStartedAt,
    )

    override fun recentEvents(limit: Int): List<HostEventView> =
        model.journal.events.value.takeLast(limit).map {
            HostEventView(it.timestampMs, it.module, it.event, it.state, it.latencyMs, it.result, it.error)
        }

    // ------------------------------------------------------------------ telemetry

    override fun telemetry(): TelemetryFrame {
        val now = nowMs()
        val world = model.world.value
        val driver = DriverTelemetry(
            held = false, owner = null, ownerLabel = null, sinceMs = 0,
            // HostServer replaces this block with the authoritative seat state; these are only
            // defaults so the frame is well formed if it is ever read directly.
            maxMagnitude = maxMagnitude(),
            holdTimeoutMs = HostProtocol.DRIVER_HOLD_TIMEOUT_MS,
            renewIntervalMs = HostProtocol.DRIVER_RENEW_INTERVAL_MS,
        )
        val espView = espTelemetry(now).copy(
            controlLink = model.links.view.value.active.takeIf { it != "NONE" },
            bleConnected = model.espBle.state.value.connection == "CONNECTED",
            wifiConnected = model.esp.state.value.connection == "CONNECTED")
        return TelemetryFrame(
            atMs = now,
            system = SystemTelemetry(
                runtimeState = world.system.runtimeState.name,
                uptimeMs = world.system.uptimeMs,
                appVersion = BuildConfig.VERSION_NAME,
                buildSha = BuildConfig.BUILD_SOURCE_SHA,
            ),
            phone = phoneTelemetry(now),
            brain = BrainTelemetry(
                status = world.brain.status.name,
                provider = world.brain.provider.takeIf { it.isNotBlank() },
                model = world.brain.modelName,
                mode = model.brainMode.value.name,
                lastLatencyMs = world.brain.lastLatencyMs,
                cloudConfigured = model.cloudConfigured.value,
            ),
            interaction = InteractionTelemetry(
                state = world.interaction.interactionState.name,
                userSpeaking = world.interaction.userSpeaking,
                lastUserText = world.interaction.lastUserText,
                lastRobotText = world.interaction.lastRobotText,
            ),
            task = TaskTelemetry(
                currentTask = world.task.currentTask,
                currentSkill = world.task.currentSkill,
                lastAction = world.task.lastAction,
                lastActionResult = world.task.lastActionResult?.name,
                resultSequence = world.task.resultSequence,
                autonomous = world.task.autonomous,
                detail = world.task.detail,
            ),
            perception = perceptionTelemetry(now),
            body = BodyTelemetry(
                bodyType = world.body.bodyType.name,
                connected = world.body.bodyConnected,
                motionState = world.body.motionState.name,
                obstacleBlocked = world.body.obstacleBlocked,
                robotBatteryPercent = world.body.robotBatteryPercent,
                // The simulated flag is carried verbatim: a console must be able to label it.
                pose = PoseView(world.body.pose.xM, world.body.pose.yM, world.body.pose.headingRad, world.body.pose.simulated),
            ),
            esp = espView,
            safety = SafetyTelemetry(
                motionStopLatch = world.safety.motionStopLatch,
                // B5e-22: without a live ESP sample the app's internal default says true, but the
                // host must report unknown. Only fresh telemetry may confirm this safety fact.
                stopConfirmed = world.safety.stopConfirmed.takeIf {
                    espView.connection == "CONNECTED" && espView.fresh
                },
                motionEpoch = world.safety.motionEpoch,
                lastDenial = world.safety.lastDenial,
            ),
            driver = driver,
            robotDetail = robotDetail(),
        )
    }

    /** Route existing authoritative ESP read-only API data to all Host clients.
     * No odometry, power or pose is recomputed here. A stale snapshot remains explicitly stale.
     */
    /**
     * Host reads already-recorded ESP trajectory from the shared robot state.
     * This is a view on the firmware history, NOT a second odometry estimator.
     * Spectators can page it over Tailscale without claiming motor authority.
     */
    /** Existing ESP history snapshots; no fake task completion or remote execution. */
    override fun robotTaskHistory(): dev.mibot.host.http.HttpResponse? {
        val state = model.esp.robotState.value
        val snapshot = state.snapshot ?: return dev.mibot.host.http.HttpResponse.json(
            503, """{"ok":false,"error":"ESP_STATE_UNAVAILABLE"}"""
        )
        if (state.stale) return dev.mibot.host.http.HttpResponse.json(
            503, """{"ok":false,"error":"ESP_STATE_STALE"}"""
        )
        val tasks = org.json.JSONArray()
        state.tasks.takeLast(100).forEach { task ->
            fun nullable(value: Any?): Any = value ?: org.json.JSONObject.NULL
            tasks.put(org.json.JSONObject()
                .put("id", nullable(task.id))
                .put("kind", nullable(task.kind))
                .put("startedAt", nullable(task.startedAt))
                .put("endedAt", nullable(task.endedAt))
                .put("reason", nullable(task.reason))
                .put("success", nullable(task.success))
                .put("distanceMm", nullable(task.distanceMm))
                .put("consumedMah", nullable(task.consumedMah))
                .put("consumedWh", nullable(task.consumedWh)))
        }
        return dev.mibot.host.http.HttpResponse.json(200,
            org.json.JSONObject().put("ok", true).put("boot", snapshot.boot)
                .put("tasks", tasks).toString())
    }

    override fun robotTrajectoryPage(after: Long, limit: Int): dev.mibot.host.http.HttpResponse? {
        val mode = model.links.view.value.mode
        if (mode == "USB_ONLY") {
            val wired = model.usbEsp.state.value
            if (wired.connection != "CONNECTED" || wired.boot <= 0 ||
                nowMs() - wired.receivedAtMs !in 0..2_000)
                return dev.mibot.host.http.HttpResponse.json(503,
                    """{"ok":false,"error":"USB_TRAJECTORY_UNAVAILABLE"}""")
            val entries = wired.trajectory.filter { it.optLong("seq") > after }
                .take(limit.coerceIn(1, 64))
            val next = entries.lastOrNull()?.optLong("seq") ?: after
            val gap = entries.firstOrNull()?.optLong("seq")?.let { it > after + 1 } ?: false
            val points = org.json.JSONArray()
            entries.forEachIndexed { i, p ->
                points.put(org.json.JSONObject(p.toString()).put("at", p.opt("atMs"))
                    .put("breakBefore", p.optBoolean("breakBefore") || i == 0 && gap))
            }
            return dev.mibot.host.http.HttpResponse.json(200,
                org.json.JSONObject().put("ok",true).put("result","TRAJECTORY_PAGE")
                    .put("boot",wired.boot).put("originId",wired.trajectoryOriginId)
                    .put("source","USB").put("nextAfter",next)
                    .put("hasMore",wired.trajectory.any { it.optLong("seq") > next } || wired.trajectoryHasMore)
                    .put("points",points).toString())
        }
        val wifi = model.esp.robotState.value
        val freshWifi = mode != "BLE_ONLY" && wifi.snapshot != null && !wifi.stale &&
            model.esp.state.value.connection == "CONNECTED"
        val ble = model.espBle.state.value
        val rich = model.espBle.richData.value
        val freshBle = mode != "WIFI_ONLY" && ble.connection == "CONNECTED" && ble.fresh &&
            rich.boot > 0 && rich.boot == ble.telemetry?.boot &&
            rich.receivedAtMs > 0 && nowMs() - rich.receivedAtMs in 0..8_000
        if (!freshWifi && !freshBle) return dev.mibot.host.http.HttpResponse.json(
            503, """{"ok":false,"error":"ESP_TRAJECTORY_UNAVAILABLE"}"""
        )
        val useWifi = freshWifi
        val boot = if (useWifi) wifi.snapshot!!.boot else rich.boot
        val origin = if (useWifi) wifi.trajectoryOriginId else rich.originId
        val entries = if (useWifi) wifi.trajectory.filter { it.plottable }.map { p ->
            org.json.JSONObject().put("seq", p.seq)
                .put("xMm", p.xMm).put("yMm", p.yMm)
                .put("headingDeg", p.headingDeg ?: org.json.JSONObject.NULL)
                .put("at", p.at ?: org.json.JSONObject.NULL)
                .put("auto", p.auto ?: org.json.JSONObject.NULL)
                .put("breakBefore", p.breakBefore)
        } else rich.trajectory.mapNotNull { raw ->
            val seq = raw.optLong("seq", -1L)
            val x = raw.optDouble("xMm", Double.NaN)
            val y = raw.optDouble("yMm", Double.NaN)
            val heading = raw.optDouble("headingDeg", Double.NaN)
            if (seq <= 0 || !x.isFinite() || !y.isFinite() || !heading.isFinite()) null
            else org.json.JSONObject().put("seq", seq)
                .put("xMm", x).put("yMm", y).put("headingDeg", heading)
                .put("at", raw.opt("atMs") ?: org.json.JSONObject.NULL)
                .put("auto", raw.opt("auto") ?: org.json.JSONObject.NULL)
                .put("breakBefore", raw.optBoolean("breakBefore", false))
        }
        val ordered = entries.sortedBy { it.optLong("seq") }
        val page = ordered.asSequence().filter { it.optLong("seq") > after }
            .take(limit.coerceIn(1, 64)).toList()
        val cursor = page.lastOrNull()?.optLong("seq") ?: after
        val gap = ordered.firstOrNull()?.optLong("seq")?.let { after < it - 1 } ?: false
        val points = org.json.JSONArray()
        page.forEachIndexed { index, item ->
            if (index == 0 && gap) item.put("breakBefore", true)
            points.put(item)
        }
        val json = org.json.JSONObject()
            .put("ok", true).put("result", "TRAJECTORY_PAGE")
            .put("boot", boot).put("originId", origin ?: org.json.JSONObject.NULL)
            .put("source", if (useWifi) "WIFI" else "BLE")
            .put("nextAfter", cursor).put("hasMore", ordered.any { it.optLong("seq") > cursor })
            .put("truncated", (if (useWifi) wifi.trajectoryTruncated else false) || gap)
            .put("points", points)
        return dev.mibot.host.http.HttpResponse.json(200, json.toString())
    }

    private fun robotDetail(): JsonObject {
        val state = model.esp.robotState.value
        val ble = model.espBle.state.value
        val linkMode = model.links.view.value.mode
        val bleFresh = linkMode != "WIFI_ONLY" && linkMode != "USB_ONLY" &&
            ble.connection == "CONNECTED" && ble.fresh && ble.telemetry != null
        // This is a cached Notify read only; the Host never requests extra GATT traffic.
        val notifiedOdom = if (bleFresh) model.espBle.latestNotifiedOdometry() else null
        val rich = model.espBle.richData.value
        val richFresh = bleFresh && rich.boot > 0 && rich.boot == ble.telemetry?.boot &&
            rich.receivedAtMs > 0 && nowMs() - rich.receivedAtMs in 0..8_000
        // BLE is a source of measured snapshots, not a reason to manufacture stale Wi-Fi data.
        val snapshot = state.snapshot?.takeUnless {
            linkMode == "BLE_ONLY" || linkMode == "USB_ONLY" || state.stale || model.esp.state.value.connection != "CONNECTED"
        }
        val output = org.json.JSONObject()
            .put("stale", snapshot == null && notifiedOdom == null && !richFresh)
            .put("staleReason", if (notifiedOdom != null) "BLE_NOTIFY" else state.staleReason)
            .put("trajectoryEstimated", state.trajectoryEstimated)
            .put("trajectoryTruncated", state.trajectoryTruncated)
            .put("originId", state.trajectoryOriginId ?: org.json.JSONObject.NULL)
        if (snapshot != null) {
            fun n(value: Any?): Any = value ?: org.json.JSONObject.NULL
            output.put("boot", snapshot.boot).put("at", n(snapshot.at))
            snapshot.pose?.let { p ->
                output.put("pose", org.json.JSONObject()
                    .put("valid", p.valid).put("reason", n(p.reason))
                    .put("xMm", n(p.xMm)).put("yMm", n(p.yMm))
                    .put("headingDeg", n(p.headingDeg)).put("speedMmS", n(p.speedMmS))
                    .put("distanceMm", n(p.distanceMm)).put("estimated", p.estimated)
                    .put("calibrated", p.calibrated).put("slipSuspected", p.slipSuspected))
            }
            snapshot.attitude?.let { a ->
                output.put("attitude", org.json.JSONObject()
                    .put("valid", a.valid).put("reason", n(a.reason))
                    .put("pitchDeg", n(a.pitchDeg)).put("rollDeg", n(a.rollDeg))
                    .put("yawDeg", n(a.yawDeg)).put("yawRateDps", n(a.gyroDps?.getOrNull(2)))
                    .put("estimated", a.estimated))
            }
            snapshot.power?.let { p ->
                output.put("power", org.json.JSONObject()
                    .put("voltageV", n(p.voltageV)).put("currentA", n(p.currentA))
                    .put("powerW", n(p.powerW)).put("averageW", n(p.averageW))
                    .put("peakW", n(p.peakW)).put("consumedMah", n(p.consumedMah))
                    .put("consumedWh", n(p.consumedWh)).put("socPercent", n(p.socPercent))
                    .put("remainingWh", n(p.remainingWh)).put("runtimeMin", n(p.runtimeMin))
                    .put("currentValid", n(p.currentValid)).put("voltageValid", n(p.voltageValid))
                    .put("socValid", n(p.socValid)).put("reason", n(p.reason)))
            }
            snapshot.task?.let { t ->
                output.put("task", org.json.JSONObject()
                    .put("active", n(t.active)).put("id", n(t.id)).put("kind", n(t.kind)))
            }
            val trajectory = org.json.JSONArray()
            state.trajectory.takeLast(64).forEach { p ->
                if (p.plottable) trajectory.put(org.json.JSONObject()
                    .put("seq", p.seq).put("xMm", p.xMm).put("yMm", p.yMm)
                    .put("headingDeg", n(p.headingDeg))
                    .put("at", n(p.at)).put("goalId", n(p.goalId))
                    .put("auto", n(p.auto)).put("breakBefore", p.breakBefore))
            }
            output.put("trajectory", trajectory)
            val history = org.json.JSONArray()
            state.powerHistory.takeLast(24).forEach { p ->
                history.put(org.json.JSONObject().put("at", n(p.at))
                    .put("voltageV", n(p.voltageV)).put("currentA", n(p.currentA))
                    .put("powerW", n(p.powerW)).put("consumedWh", n(p.consumedWh)))
            }
            output.put("powerHistory", history)
        } else if (bleFresh) {
            output.put("boot", ble.telemetry!!.boot).put("at", ble.telemetry!!.at)
        }
        if (snapshot == null && richFresh) {
            fun value(json: org.json.JSONObject, key: String): Any =
                json.opt(key).takeUnless { it == null || it == org.json.JSONObject.NULL }
                    ?: org.json.JSONObject.NULL
            if (rich.trajectory.isNotEmpty()) {
                val trail = org.json.JSONArray()
                rich.trajectory.takeLast(64).forEach { point ->
                    fun reading(key: String): Any =
                        point.opt(key).takeUnless { it == null || it == org.json.JSONObject.NULL }
                            ?: org.json.JSONObject.NULL
                    trail.put(org.json.JSONObject()
                        .put("seq", reading("seq")).put("at", reading("atMs"))
                        .put("xMm", reading("xMm")).put("yMm", reading("yMm"))
                        .put("headingDeg", reading("headingDeg"))
                        .put("auto", reading("auto"))
                        .put("breakBefore", reading("breakBefore")))
                }
                output.put("trajectory", trail)
                rich.originId?.let { output.put("originId", it) }
            }
            rich.odometry?.let { pose ->
                output.put("pose", org.json.JSONObject()
                    .put("valid", pose.optBoolean("valid", false))
                    .put("reason", value(pose, "reason"))
                    .put("xMm", value(pose, "xMm")).put("yMm", value(pose, "yMm"))
                    .put("headingDeg", value(pose, "headingDeg"))
                    .put("distanceMm", value(pose, "distanceMm"))
                    .put("speedMmS", value(pose, "linearMmS"))
                    .put("calibrated", pose.optBoolean("geometryCalibrated", false))
                    .put("estimated", !pose.optBoolean("geometryCalibrated", false)))
            }
            rich.imu?.let { imu ->
                output.put("attitude", org.json.JSONObject()
                    .put("valid", imu.optBoolean("imuValid", false))
                    .put("reason", value(imu, "imuReason"))
                    .put("pitchDeg", value(imu, "pitchDeg"))
                    .put("rollDeg", value(imu, "rollDeg"))
                    .put("yawDeg", value(imu, "yawAngleDeg"))
                    .put("yawRateDps", value(imu, "yawRateDps"))
                    .put("estimated", true))
            }
            rich.power?.let { power ->
                output.put("power", org.json.JSONObject()
                    .put("voltageValid", power.optBoolean("voltageValid", false))
                    .put("currentValid", power.optBoolean("currentValid", false))
                    .put("socValid", power.optBoolean("socValid", false))
                    .put("reason", value(power, "reason"))
                    .put("voltageV", value(power, "busV"))
                    .put("currentA", value(power, "currentA"))
                    .put("powerW", value(power, "powerW"))
                    .put("consumedMah", value(power, "chargeMah"))
                    .put("consumedWh", value(power, "energyWh"))
                    .put("socPercent", value(power, "socPercent")))
            }
        }
        // The 5 Hz firmware sample takes precedence over a slower background BLEPAGE.
        // Do not use Android receive time as ESP sampling time or invent distance/speed.
        if (snapshot == null && notifiedOdom != null) {
            val n = notifiedOdom.raw
            output.put("boot", notifiedOdom.boot)
                .put("at", notifiedOdom.espAtMs)
                .put("originId", notifiedOdom.originId ?: org.json.JSONObject.NULL)
                .put("pose", org.json.JSONObject()
                    .put("valid", true).put("reason", "BLE_NOTIFY")
                    .put("xMm", n.optDouble("xMm"))
                    .put("yMm", n.optDouble("yMm"))
                    .put("headingDeg", n.optDouble("headingDeg"))
                    .put("sampledAtMs", notifiedOdom.sampledAtMs)
                    .put("conservativeAgeMs", notifiedOdom.conservativeAgeMs)
                    .put("estimated", true))
        }
        // In wired mode the remote Host must advertise the actual USB snapshots,
        // not stale values left over from a previous Wi-Fi/BLE session.
        if (linkMode == "USB_ONLY") {
            val wired = model.usbEsp.state.value
            val current = wired.connection == "CONNECTED" && wired.boot > 0 &&
                nowMs() - wired.receivedAtMs in 0..2_000
            output.put("stale", !current)
                .put("staleReason", if (current) "USB" else "USB_DISCONNECTED")
                .put("trajectory",org.json.JSONArray(if (current) wired.trajectory.takeLast(128) else emptyList()))
                .put("powerHistory", org.json.JSONArray())
            if (current) {
                output.put("boot", wired.boot).put("at", wired.espAtMs)
                val readingsFresh = wired.sensorReceivedAtMs > 0 &&
                    nowMs() - wired.sensorReceivedAtMs in 0..4_000
                if (readingsFresh) {
                    fun pick(json: org.json.JSONObject, key: String): Any =
                        json.opt(key).takeUnless { it == null || it == org.json.JSONObject.NULL }
                            ?: org.json.JSONObject.NULL
                    wired.odometry?.let { odom ->
                        output.put("originId", pick(odom,"originId"))
                        output.put("pose", org.json.JSONObject()
                            .put("valid", odom.optBoolean("valid", false))
                            .put("reason", pick(odom,"reason"))
                            .put("xMm",pick(odom,"xMm"))
                            .put("yMm",pick(odom,"yMm"))
                            .put("headingDeg",pick(odom,"headingDeg"))
                            .put("speedMmS",pick(odom,"linearMmS"))
                            .put("distanceMm",pick(odom,"distanceMm"))
                            .put("calibrated",odom.optBoolean("geometryCalibrated",false))
                            .put("estimated",true))
                    }
                    wired.imu?.let { imu ->
                        output.put("attitude",org.json.JSONObject()
                            .put("valid",imu.optBoolean("imuValid",false))
                            .put("yawDeg",pick(imu,"yawAngleDeg"))
                            .put("yawRateDps",pick(imu,"yawRateDps"))
                            .put("reason",pick(imu,"imuReason"))
                            .put("estimated",true))
                    }
                    wired.power?.let { battery ->
                        output.put("power",org.json.JSONObject()
                            .put("voltageV",pick(battery,"busV"))
                            .put("currentA",pick(battery,"currentA"))
                            .put("powerW",pick(battery,"powerW"))
                            .put("socPercent",pick(battery,"socPercent"))
                            .put("voltageValid",battery.optBoolean("voltageValid",false))
                            .put("currentValid",battery.optBoolean("currentValid",false))
                            .put("socValid",battery.optBoolean("socValid",false))
                            .put("reason",pick(battery,"reason")))
                    }
                }
            }
        }
        // Explicitly report the transport selected by the shared controller.
        // The generic ESP telemetry frame may be sourced from a different,
        // more recently polled link and must not decide remote WASD readiness.
        val control = model.links.navigationTaskStatus()
        output.put("control", org.json.JSONObject()
            .put("mode", control.mode.name)
            .put("taskLink", control.taskLink ?: org.json.JSONObject.NULL)
            .put("boot", control.boot ?: org.json.JSONObject.NULL)
            .put("owner", control.owner)
            .put("armed", control.armed)
            .put("available", control.available)
            .put("fault", control.fault)
            .put("reason", control.reason))
        model.currentEspGoal.value?.let { output.put("goal", it) }
        // Philips gimbal: independent BLE hardware. `state`/`yawDeg` are app-side facts (the yaw is an
        // estimate, the device has no absolute read-back), `mode` is the persisted speed channel, and
        // `hasPitchAxis=false` says the up/down buttons cannot move anything. A console must show
        // DISCONNECTED instead of guessing, and must not promise tilt.
        output.put("gimbal", org.json.JSONObject()
            .put("state", model.gimbalState.value.name)
            .put("ready", model.gimbalReady)
            .put("yawDeg", Math.round(model.gimbalYawDeg.value * 10.0) / 10.0)
            .put("mode", model.gimbalChannel.value.name)
            .put("hasPitchAxis", false))
        return com.google.gson.JsonParser.parseString(output.toString()).asJsonObject
    }

    /**
     * Battery, charging and network come from OS broadcasts and are current by construction. The
     * resource metrics come from the five-second sampler, so `ageMs` refers to that sample and `fresh`
     * says whether it is still within the window.
     */
    private fun phoneTelemetry(now: Long): PhoneTelemetryView {
        val phone = model.world.value.phone
        val ageMs = phone.resourceAtMs?.let { (now - it).coerceAtLeast(0) }
        return PhoneTelemetryView(
            batteryPercent = phone.batteryPercent,
            charging = phone.charging,
            batteryTemperatureC = phone.batteryTemperatureC,
            networkAvailable = phone.networkAvailable,
            processPssMb = phone.processPssMb,
            processCpuPercent = phone.processCpuPercent,
            thermalStatus = phone.thermalStatus,
            ageMs = ageMs,
            fresh = ageMs == null || ageMs <= HostProtocol.PHONE_FRESH_MS,
        )
    }

    /**
     * Person visibility is only asserted while the frame is live, mirroring
     * `RobotRuntime.controlSnapshot`: a stale frame means the answer is unknown, not the last one.
     */
    private fun perceptionTelemetry(now: Long): PerceptionTelemetry {
        val perception = model.world.value.perception
        val ageMs = perception.lastFrameAtMs?.let { (now - it).coerceAtLeast(0) }
        val fresh = ageMs != null && ageMs <= HostProtocol.PERCEPTION_FRESH_MS
        val usable = fresh && perception.cameraRunning && perception.cameraHealthy == true
        return PerceptionTelemetry(
            cameraAvailable = perception.cameraAvailable,
            cameraRunning = perception.cameraRunning,
            cameraHealthy = perception.cameraHealthy,
            frameAgeMs = ageMs,
            fresh = fresh,
            frameId = perception.frameId.takeIf { it >= 0 },
            personVisible = perception.personVisible.takeIf { usable },
            personCount = perception.personCount.takeIf { usable },
            objects = perception.objects?.take(32)?.map {
                DetectedObjectView(it.className, it.confidence, it.position.name)
            },
            latencyMs = perception.perceptionLatencyMs,
            source = perception.provider,
        )
    }

    /**
     * The ESP block is taken from whichever link reported most recently, which is what
     * `DualLinkController` uses to describe the controller's real owner. When neither link has fresh
     * telemetry nothing is asserted — a disconnected ESP is unknown, not zero.
     */
    private fun espTelemetry(now: Long): EspTelemetry {
        if (model.links.view.value.mode == "USB_ONLY") {
            val wired = model.usbEsp.state.value
            val fresh = wired.connection == "CONNECTED" && wired.boot > 0 &&
                wired.receivedAtMs > 0 && now - wired.receivedAtMs in 0..HostProtocol.ESP_FRESH_MS
            val raw = wired.status.takeIf { fresh }
            val pwm = raw?.optJSONArray("pwm")?.takeIf { it.length() == 4 }
                ?.let { a -> (0..3).map { a.optInt(it) } }
            val counts = raw?.optJSONArray("counts")?.takeIf { it.length() == 4 }
                ?.let { a -> (0..3).map { a.optLong(it) } }
            return EspTelemetry(
                connection = wired.connection, fresh = fresh,
                ageMs = if (fresh) now - wired.receivedAtMs else null,
                link = "USB", firmware = raw?.optString("firmware")?.takeIf { it.isNotBlank() },
                ip = null, owner = wired.owner.takeIf { fresh && it in ESP_OWNERS },
                ownerSession = wired.ownerSession.takeIf { fresh && it > 0 },
                enabled = wired.enabled.takeIf { fresh }, armed = wired.armed.takeIf { fresh },
                fault = wired.fault.takeIf { fresh },
                watchdogExpired = raw?.optBoolean("watchdogExpired"),
                manualPwmMode = null, manualPwmCeiling = raw?.optInt("manualPwmCeiling"),
                pwm = pwm, counts = counts, stopCounter = wired.stopCounter.takeIf { fresh },
                rttMs = null, source = if (fresh) "esp-usb" else null,
            )
        }
        val wifi = model.esp.state.value
        val ble = model.espBle.state.value
        val wifiAt = wifi.receivedAt
        val bleAt = ble.receivedAt
        val wifiFresh = wifiAt > 0 && now - wifiAt in 0..HostProtocol.ESP_FRESH_MS
        val bleFresh = bleAt > 0 && now - bleAt in 0..HostProtocol.ESP_FRESH_MS
        if (wifiFresh && (!bleFresh || wifiAt >= bleAt)) {
            return EspTelemetry(
                connection = wifi.connection,
                fresh = true,
                ageMs = now - wifiAt,
                link = "WIFI",
                firmware = wifi.firmware.takeIf { it != "UNKNOWN" },
                ip = wifi.ip.takeIf { it != "UNKNOWN" },
                owner = wifi.owner.takeIf { it in ESP_OWNERS },
                ownerSession = wifi.ownerSession.takeIf { it > 0 },
                enabled = wifi.enabled,
                armed = wifi.armed,
                fault = wifi.fault,
                watchdogExpired = wifi.watchdogExpired,
                manualPwmMode = wifi.manualPwmMode,
                manualPwmCeiling = wifi.manualPwmCeiling,
                pwm = wifi.pwm.takeIf { it.size == 4 },
                counts = wifi.counts.takeIf { it.size == 4 },
                measuredCps = wifi.measuredCps.takeIf { wifi.speedAvailable && it.size == 4 }
                    ?.mapIndexed { index, value ->
                        value.takeIf { it.isFinite() && (wifi.speedHealthy and (1 shl index)) != 0 }
                    },
                targetCps = wifi.targetCps.takeIf { wifi.speedAvailable && it.size == 4 }
                    ?.mapIndexed { index, value ->
                        value.takeIf { it.isFinite() && (wifi.speedHealthy and (1 shl index)) != 0 }
                    },
                stopCounter = wifi.stopCounter,
                rttMs = wifi.roundTripMs,
                source = "esp-wifi",
            )
        }
        val status = ble.telemetry
        if (bleFresh && status != null) {
            // `link` is the link this sample arrived over, which is BLE by construction. `source` is a
            // different fact: it is whichever transport the firmware names as owning motion, and a
            // BLE sample can say WIFI. Reporting `source` as `link` would mix the two.
            //
            // `owner` and `ownerSession` are that firmware-reported fact, translated the way
            // `DualLinkController` translates it for the same field, so both links describe one firmware
            // state the same way. [espOwner] holds the mapping and the one asymmetry in it: our own
            // session is published only while this app still holds it, another link's is published as
            // reported.
            val (owner, ownerSession) = espOwner(
                source = status.source,
                session = status.session,
                reportedOwnerSession = status.ownerSession,
                motionOwned = ble.motionOwned,
            )
            return EspTelemetry(
                connection = ble.connection,
                fresh = true,
                ageMs = now - bleAt,
                link = "BLE",
                firmware = status.firmware.takeIf { it != "UNKNOWN" },
                // BLE reports addresses, not an IP; claiming one would be invented data.
                ip = null,
                owner = owner,
                ownerSession = ownerSession,
                enabled = status.enabled,
                armed = status.armed,
                fault = status.fault,
                watchdogExpired = null,
                // The ceiling is a firmware capability, not a per-sample measurement. BLE frames do
                // not carry it, but the Wi-Fi link to the same ESP does; without this a remote
                // console falls back to its own default ceiling whenever a BLE sample is newer
                // (which is almost always, since BLE heartbeats outpace Wi-Fi polling).
                manualPwmMode = null,
                manualPwmCeiling = status.manualPwmCeiling
                    ?: wifi.manualPwmCeiling.takeIf { wifi.receivedAt > 0 },
                pwm = status.pwm.takeIf { it.size == 4 },
                counts = status.counts.takeIf { it.size == 4 },
                stopCounter = status.stopCounter,
                rttMs = null,
                source = "esp-ble",
            )
        }
        return EspTelemetry(
            connection = if (wifi.connection != "DISCONNECTED") wifi.connection else ble.connection,
            fresh = false,
            ageMs = null,
            link = model.links.view.value.active.takeIf { it != "NONE" },
            firmware = null, ip = null, owner = null, ownerSession = null, enabled = null, armed = null,
            fault = null, watchdogExpired = null, manualPwmMode = null, manualPwmCeiling = null,
            pwm = null, counts = null, stopCounter = null, rttMs = null, source = null,
        )
    }

    // ------------------------------------------------------------------ commands

    override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) {
        when (command) {
            // These suspend dispatchers run on the view model's main dispatcher. The HostServer
            // fence already checked at dispatch entry, but a coroutine that starts after a STOP
            // would otherwise still execute; compare the runtime motion epoch before dispatching.
            is HostCommand.Action -> {
                val epochAtEntry = model.world.value.safety.motionEpoch
                model.viewModelScope.launch {
                    if (RemoteAsyncCommandFence.stale(epochAtEntry, model.world.value.safety.motionEpoch)) {
                        respond(CommandOutcome(AckStatus.REJECTED, "STOP 已发生，过期指令未下发"))
                    } else {
                        respond(dispatchOutcome("RobotAction", command.json))
                    }
                }
            }
            is HostCommand.Function -> {
                val epochAtEntry = model.world.value.safety.motionEpoch
                model.viewModelScope.launch {
                    if (RemoteAsyncCommandFence.stale(epochAtEntry, model.world.value.safety.motionEpoch)) {
                        respond(CommandOutcome(AckStatus.REJECTED, "STOP 已发生，过期指令未下发"))
                    } else {
                        respond(functionOutcome(command))
                    }
                }
            }
            else -> main.post {
                respond(
                    when (command) {
                        is HostCommand.Hold -> {
                            // HOLD is a live human gesture: let the same DualLinkController
                            // acquire/ARM the transport as on the Mi9 pad, never a second motor path.
                            val esp = model.esp.state.value
                            val ble = model.espBle.state.value
                            val usb = model.usbEsp.state.value
                            val mode = model.links.view.value.mode
                            val magnitude = maxOf(kotlin.math.abs(command.left), kotlin.math.abs(command.right))
                            val pressLive = model.links.view.value.holding
                            val ownPress = remotePressLive()
                            val now = nowMs()
                            // Fault and latch are controller/safety facts, not per-transport properties.
                            // Reading the link that happens to be selected would let a fault reported on
                            // the other in-place link pass through as "healthy".
                            val wifiFresh = esp.connection == "CONNECTED" && esp.receivedAt > 0 &&
                                now - esp.receivedAt in 0..2_000L
                            val bleFault = ble.connection == "CONNECTED" && ble.fresh &&
                                ble.telemetry?.fault == true
                            val usbFault = usb.connection == "CONNECTED" && usb.fault
                            val chassisFault = (wifiFresh && esp.fault) || bleFault || usbFault
                            // The fenced latch (Runtime latch + authorized motion epoch) is the same
                            // signal the on-device pad and DualLinkController use. Reading the raw
                            // latch would wrongly refuse the explicit post-STOP gesture that
                            // prepareManualMotion just authorized.
                            val effectiveStopLatched = model.links.stopLatch?.invoke()
                                ?: model.world.value.safety.motionStopLatch
                            val stopLatched = effectiveStopLatched ||
                                (esp.connection == "CONNECTED" && esp.estopLatched == true) ||
                                (ble.connection == "CONNECTED" && ble.estopLatched == true)
                            val wifiDecision = RemoteDriveGate.evaluate(RemoteDriveInputs(
                                connection = esp.connection,
                                enabled = esp.enabled,
                                fault = chassisFault,
                                receivedAtMs = esp.receivedAt,
                                magnitude = magnitude,
                                nowMs = now,
                                pressAlreadyLive = pressLive,
                                pressOwnedByRemote = ownPress,
                                stopLatched = stopLatched,
                            ), driveEnabled = RemoteDriveGate.REMOTE_MANUAL_DRIVE_ENABLED)
                            val bleStatus = ble.telemetry
                            // The remote client also uses one-gesture acquisition: don't require
                            // the ESP to be already owned/armed before the first HOLD.
                            val bleCanDrive = ble.connection == "CONNECTED" && ble.fresh &&
                                bleStatus?.enabled == true && bleStatus.fault == false
                            val bleDecision = RemoteDriveGate.evaluateBle(RemoteBleDriveInputs(
                                connected = ble.connection == "CONNECTED",
                                fresh = ble.fresh,
                                enabled = bleStatus?.enabled == true,
                                fault = chassisFault,
                                magnitude = magnitude,
                                pressAlreadyLive = pressLive,
                                pressOwnedByRemote = ownPress,
                                stopLatched = stopLatched,
                            ), driveEnabled = RemoteDriveGate.REMOTE_MANUAL_DRIVE_ENABLED)
                            // USB is a peer manual link: in USB_ONLY the Wi-Fi/BLE samples are irrelevant
                            // and must not decide whether a wired press is allowed.
                            val usbDecision = RemoteDriveGate.evaluateUsb(RemoteUsbDriveInputs(
                                connection = usb.connection,
                                enabled = usb.enabled,
                                fault = usbFault || (mode == "USB_ONLY" && chassisFault),
                                receivedAtMs = usb.receivedAtMs,
                                nowMs = now,
                                magnitude = magnitude,
                                pressAlreadyLive = pressLive,
                                pressOwnedByRemote = ownPress,
                                stopLatched = stopLatched,
                                lastControlAckAtMs = usb.lastControlAckAtMs,
                            ), driveEnabled = RemoteDriveGate.REMOTE_MANUAL_DRIVE_ENABLED)
                            val decision = when (mode) {
                                "USB_ONLY" -> usbDecision
                                "BLE_ONLY" -> bleDecision
                                "WIFI_ONLY" -> wifiDecision
                                else -> if (bleCanDrive) bleDecision else wifiDecision
                            }
                            // A remote human takes priority over a vision trial. The
                            // first HOLD cancels autonomous motion and issues STOP;
                            // only a subsequent HOLD may drive after ESP confirms idle.
                            if (model.visionNavigation.cancelForManualTakeover()) {
                                CommandOutcome(AckStatus.REJECTED,
                                    "vision navigation stopped; retry after STOP acknowledgement")
                            } else when (decision) {
                                is RemoteDriveDecision.Refuse ->
                                    // Say which firmware and which link refused, so the operator can tell
                                    // "the ESP is unreachable" from "I have not pressed ARM". Both refusal
                                    // reasons read the same without this, and an operator who has just
                                    // restarted the robot blames the console.
                                    CommandOutcome(AckStatus.REJECTED, "${decision.reason}${refusalContext(esp)}")
                                RemoteDriveDecision.Allow -> {
                                    // The controller is the authority on press ownership: REMOTE_OWNER must be
                                    // passed here and to endHold, and a refusal must never be silent.
                                    if (!model.links.beginHold(MotionIntent.Drive(command.left, command.right), REMOTE_OWNER)) {
                                        CommandOutcome(AckStatus.REJECTED, "another driver owns the press")
                                    } else {
                                        CommandOutcome(AckStatus.DONE, "press renewed")
                                    }
                                }
                            }
                        }
                        HostCommand.Release -> {
                            // Never release a press this console did not start: the host watchdog must
                            // not be able to cancel the operator's local hold. REMOTE_OWNER is passed
                            // explicitly — relying on the default would resolve to LOCAL_OWNER and
                            // either release the operator's press or be dropped as "not mine".
                            if (!remotePressLive()) {
                                CommandOutcome(AckStatus.REJECTED, "no remote press is outstanding")
                            } else {
                                model.links.endHold("远程松手", REMOTE_OWNER)
                                CommandOutcome(AckStatus.DONE, "press released")
                            }
                        }
                        HostCommand.Stop -> {
                            model.stop()
                            CommandOutcome(AckStatus.DONE, "stop issued through the existing STOP path")
                        }
                        HostCommand.EmergencyStop -> {
                            model.emergencyStop()
                            CommandOutcome(AckStatus.DONE, "emergency stop issued through the existing STOP path")
                        }
                        HostCommand.ClearStop -> {
                            model.acknowledgeEmergency()
                            CommandOutcome(AckStatus.DONE, "e-stop latch released; ARM stays explicit")
                        }
                        is HostCommand.Text -> {
                            // Same gate as the on-device console, so a remote request cannot bypass it.
                            if (model.submitConsole(command.text)) {
                                CommandOutcome(AckStatus.ACCEPTED,
                                    "accepted by the console gate; the outcome shows up as task.resultSequence")
                            } else {
                                CommandOutcome(AckStatus.REJECTED, model.notice.value.ifBlank { "console gate refused the request" })
                            }
                        }
                        else -> CommandOutcome(AckStatus.UNSUPPORTED, "unsupported command")
                    }
                )
            }
        }
    }

    /**
     * Firmware version and link state for a refused press.
     *
     * The firmware matters because an unreachable ESP is not always the operator's fault: a known
     * firmware defect pins the network at `CONNECTING`, and telemetry never becomes fresh. Without the
     * version in the message, that reads identically to "you forgot to press ARM".
     */
    private fun refusalContext(esp: dev.mibot.runtime.esp.EspWifiState): String {
        val firmware = esp.firmware.takeIf { it.isNotBlank() && it != "UNKNOWN" } ?: "未知固件"
        return " [link=${esp.connection}, firmware=$firmware]"
    }

    private suspend fun dispatchOutcome(label: String, json: String): CommandOutcome {
        val result = model.runtime.actions.dispatchJson(json)
        return CommandOutcome(mapStatus(result.status), "$label: ${result.detail}")
    }

    /**
     * Only the three capabilities that already have a deterministic `RobotAction` are wired. Anything
     * else answers UNSUPPORTED rather than pretending to work.
     */
    private suspend fun functionOutcome(command: HostCommand.Function): CommandOutcome {
        val params = command.params
        // Gimbal FUNCTIONs (MIBOT-REMOTE/1 §4.1): each validates its own params and answers
        // REJECTED with a reason rather than being silently dropped.
        gimbalRouter.handle(command.name, params)?.let { return it }
        if (command.name == "REMOTE_READY") return remoteReadyOutcome()
        if (command.name == "ODOM_RESET") {
            if (model.links.view.value.mode == "BLE_ONLY")
                return CommandOutcome(AckStatus.UNSUPPORTED,
                    "ODOM_RESET requires ESP Wi-Fi; BLE-only does not expose a reset command")
            if (model.currentEspGoal.value?.optBoolean("active") == true)
                return CommandOutcome(AckStatus.REJECTED, "ESP finite goal is active")
            val result = if (model.links.view.value.mode == "USB_ONLY")
                model.usbEsp.resetOdometryOrigin()
            else model.esp.resetOdometryOrigin()
            return CommandOutcome(
                if (result.startsWith("已重置")) AckStatus.DONE else AckStatus.REJECTED,
                result
            )
        }
        if (command.name == "FINITE_GOAL") {
            val raw = params.string("command")
                ?: return CommandOutcome(AckStatus.REJECTED, "missing finite goal command")
            if (raw.length !in 1..384 || raw.any { it.code !in 32..126 } ||
                raw.substringBefore(' ') !in setOf("MOVE", "ROT", "ARC", "TASK")) {
                return CommandOutcome(AckStatus.REJECTED, "unsupported finite goal grammar")
            }
            if (model.currentEspGoal.value?.optBoolean("active") == true)
                return CommandOutcome(AckStatus.REJECTED, "another ESP goal is active")
            val result = model.sendEspFiniteGoalResult(raw)
            return CommandOutcome(
                RemoteFiniteGoalSettlement.status(result.state),
                RemoteFiniteGoalSettlement.detail(result),
            )
        }
        val json: String? = when (command.name) {
            "SET_EXPRESSION" -> {
                val expression = params.string("expression")
                    ?: return CommandOutcome(AckStatus.REJECTED, "SET_EXPRESSION needs an expression")
                val holdMs = params.long("holdMs") ?: 2_000L
                val action = runCatching { RobotAction.SetExpression(FaceExpression.valueOf(expression), holdMs) }
                    .getOrNull() ?: return CommandOutcome(AckStatus.REJECTED, "unknown expression")
                encode(action)
            }
            "SPEAK" -> {
                val text = params.string("text")
                    ?: return CommandOutcome(AckStatus.REJECTED, "SPEAK needs text")
                encode(RobotAction.Speak(text))
                    ?: return CommandOutcome(AckStatus.REJECTED, "speech must contain 1–500 characters")
            }
            "LOOK_AT" -> {
                val x = params.double("x") ?: return CommandOutcome(AckStatus.REJECTED, "LOOK_AT needs x")
                val y = params.double("y") ?: return CommandOutcome(AckStatus.REJECTED, "LOOK_AT needs y")
                val holdMs = params.long("holdMs") ?: 2_000L
                encode(RobotAction.LookAt(x, y, holdMs))
                    ?: return CommandOutcome(AckStatus.REJECTED, "gaze target or hold out of range")
            }
            else -> {
                // Documented as PLANNED: the entry point exists, the remote authorization does not.
                val planned = setOf("CAMERA_SET_ENABLED", "BRAIN_SET_MODE", "LIVING_SET_ENABLED", "RESUME_MOTION")
                val detail = if (command.name in planned) {
                    "${command.name} is not exposed to remote consoles yet"
                } else {
                    "unknown function ${command.name}"
                }
                return CommandOutcome(AckStatus.UNSUPPORTED, detail)
            }
        }
        // The action validator is the last word: a value it refuses never reaches the Runtime.
        if (json == null) return CommandOutcome(AckStatus.REJECTED, "${command.name} was refused by the action validator")
        return dispatchOutcome(command.name, json)
    }

    /**
     * REMOTE_READY is a read-only readiness check and an explicit user preparation action.
     * It does NOT TAKEOVER or ARM; only a live HOLD enters DualLinkController.beginHold().
     * This removes the old "already armed before the first press" circular dependency.
     */
    private suspend fun remoteReadyOutcome(): CommandOutcome {
        if (!model.prepareManualMotion())
            return CommandOutcome(AckStatus.REJECTED, "Mi9 STOP latch / local control state is not ready")
        val mode = model.links.view.value.mode
        val ble = model.espBle.state.value
        val wifi = model.esp.state.value
        val bleReady = ble.connection == "CONNECTED" && ble.fresh &&
            ble.telemetry?.enabled == true && ble.telemetry?.fault == false
        val wifiReady = wifi.connection == "CONNECTED" && wifi.session > 0 &&
            wifi.enabled && !wifi.fault
        val available = when (mode) {
            "USB_ONLY" -> model.usbEsp.state.value.let { s ->
                s.connection == "CONNECTED" && s.boot > 0 && s.enabled && !s.fault &&
                    s.receivedAtMs > 0 && nowMs() - s.receivedAtMs in 0..2_000
            }
            "BLE_ONLY" -> bleReady
            "WIFI_ONLY" -> wifiReady
            else -> bleReady || wifiReady
        }
        return if (available) CommandOutcome(AckStatus.DONE,
            "ESP transport ready; TAKEOVER and ARM occur on the first live HOLD")
        else CommandOutcome(AckStatus.REJECTED, "selected ESP control transport unavailable")
    }

    /** Validates through the same encoder the on-device path uses, so an invalid action never leaves here. */
    private fun encode(action: RobotAction): String? = runCatching { RobotActionJson.encode(action) }.getOrNull()

    private fun mapStatus(status: ControlStatus): AckStatus = when (status) {
        ControlStatus.SUCCESS -> AckStatus.DONE
        ControlStatus.REJECTED, ControlStatus.INVALID -> AckStatus.REJECTED
        ControlStatus.UNSUPPORTED -> AckStatus.UNSUPPORTED
        ControlStatus.CANCELLED -> AckStatus.REJECTED
        ControlStatus.DISCONNECTED, ControlStatus.TIMEOUT, ControlStatus.FAILED -> AckStatus.FAILED
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.long(name: String): Long? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let { runCatching { it.asLong }.getOrNull() }

    private fun JsonObject.double(name: String): Double? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let { runCatching { it.asDouble }.getOrNull() }

    private companion object {
        val ESP_OWNERS = setOf("WIFI", "BLE", "USB", "NONE")
    }
}
