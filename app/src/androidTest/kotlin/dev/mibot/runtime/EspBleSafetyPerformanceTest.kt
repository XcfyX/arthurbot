package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.esp.*
import dev.mibot.runtime.esp.ble.EspBleClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Opt-in wheels-lifted tests. HTTP observes real ESP output; never infers output from stop(). */
class EspBleSafetyPerformanceTest {
    @Test fun wifiOnlyTaskAndManualLease() = runBlocking<Unit> {
        val i = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("wheelsLifted") == "true")
        val base = requireNotNull(args.getString("espUrl"))
        require(base.matches(Regex("http://192\\.168\\.137\\.[0-9]{1,3}")))
        val boot = requireNotNull(args.getString("expectedBoot")).toLong()
        val runtime = EspDeviceTestRuntime()
        val model = runtime.open()
        val wifi = model.esp
        val report = JSONObject()
        val out = File(i.targetContext.filesDir, "wifi-only-safety.json")
        suspend fun http(path: String): JSONObject = withContext(Dispatchers.IO) {
            val c = URL(base + path).openConnection() as HttpURLConnection
            c.connectTimeout = 1500; c.readTimeout = 1500
            try { JSONObject(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() }
        }
        suspend fun waitFor(ms: Long, condition: suspend () -> Boolean) {
            val end = SystemClock.elapsedRealtime()+ms
            while (!condition()) { check(SystemClock.elapsedRealtime() < end) { "WIFI_CONDITION_TIMEOUT" }; delay(20) }
        }
        fun zero(s: JSONObject) = (0..3).all { s.getJSONArray("pwm").getInt(it) == 0 }
        try {
            withContext(Dispatchers.Main) {
                model.foreground(true)
                model.links.setControlMode(EspControlMode.WIFI_ONLY)
                model.espBle.restoreAuthorizedConnection()
                wifi.connect(base, wifi.savedToken())
            }
            waitFor(45_000) { wifi.state.value.connection == "CONNECTED" }
            check(wifi.state.value.boot == boot)
            check(!http("/api/goal").getBoolean("active") && zero(http("/api/status")))
            val id = (SystemClock.elapsedRealtime()%900_000_000L+1_000_000_000L).toInt()
            val receipt = withContext(Dispatchers.Main) { model.links.submitFiniteGoal("TASK $id 1 M20/60", boot) }
            report.put("taskSubmit", receipt.toString())
            check(receipt.accepted && receipt.transport == "WIFI")
            waitFor(8_000) { !http("/api/goal").getBoolean("active") }
            val task = withContext(Dispatchers.Main) { wifi.readFiniteGoalById(id) }
            report.put("taskResult", task)
            check(task?.optBoolean("found") == true)
            val odom = withContext(Dispatchers.Main) { model.links.readNavigationOdometry(5_000) }
            report.put("odomSource", odom?.transport).put("odomBoot", odom?.boot)
            check(odom?.transport == "WIFI" && odom.boot == boot)
            withContext(Dispatchers.Main) {
                check(model.prepareManualMotion())
                check(model.links.beginHold(dev.mibot.core.link.MotionIntent.Drive(60,60)))
            }
            waitFor(5_000) { !zero(http("/api/status")) }
            val lostAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { wifi.pauseMotionRenewalForDiagnostics() }
            waitFor(2_000) { zero(http("/api/status")) }
            val watchdogZeroMs = SystemClock.elapsedRealtime() - lostAt
            report.put("watchdogPwmZeroObservedMs", watchdogZeroMs)
            // Stopping is only a safety property if it is bounded: a watchdog that eventually zeroes
            // output after ten seconds left the wheels driving far too long.
            check(watchdogZeroMs <= 2_000) { "watchdog zero latency ${watchdogZeroMs}ms exceeds 2000ms" }
            withContext(Dispatchers.Main) { model.links.endHold("test release"); wifi.stop(StopCallerTag.USER_STOP_BTN) }
            waitFor(5_000) { wifi.state.value.stopAck in listOf("ESP_ACK_STOP", "HTTP_ACK_STOP") }
            report.put("stopAck", wifi.state.value.stopAck).put("finalStatus", http("/api/status"))
        } finally {
            report.put("wifiConnection", wifi.state.value.connection).put("wifiError", wifi.state.value.error)
                .put("wifiSocketFailure", wifi.state.value.socketFailure).put("wifiBoot", wifi.state.value.boot)
            withContext(Dispatchers.Main) { wifi.stop(StopCallerTag.USER_STOP_BTN); model.links.setControlMode(EspControlMode.AUTO_BLE) }
            delay(300)
            out.writeText(report.toString(2))
            runtime.close()
        }
    }

    @Test fun stopDuringUploadMustFenceCommit() = runBlocking<Unit> {
        val i = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("wheelsLifted") == "true")
        val runtime = EspDeviceTestRuntime()
        val model = runtime.open()
        val ble = model.espBle
        val out = File(i.targetContext.filesDir, "ble-upload-stop.json")
        val report = JSONObject()
        suspend fun query(frame: String): JSONObject? = withContext(Dispatchers.Main) {
            // Test the existing private serialized transport, including a deliberate post-STOP commit.
            kotlin.coroutines.suspendCoroutine { continuation ->
                val method = EspBleClient::class.java.getDeclaredMethod("taskQuery", String::class.java, kotlin.coroutines.Continuation::class.java)
                method.isAccessible = true
                val value = method.invoke(ble, frame, continuation)
                if (value !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED)
                    continuation.resumeWith(Result.success(value as JSONObject?))
            }
        }
        try {
            withContext(Dispatchers.Main) { check(ble.restoreAuthorizedConnection()) }
            val until = SystemClock.elapsedRealtime() + 45_000
            while (ble.state.value.connection != "CONNECTED" && SystemClock.elapsedRealtime() < until) delay(50)
            val status = requireNotNull(ble.state.value.telemetry)
            check(!status.armed && !status.fault && status.pwm.all { it == 0 })
            val id = (SystemClock.elapsedRealtime() % 900_000_000L + 1_000_000_000L).toInt()
            val command = "TASK $id 16 " + (0..15).joinToString(" ") { if (it % 2 == 0) "M5/60" else "M-5/60" }
            val checksum = java.util.zip.Adler32().apply { update(command.toByteArray(Charsets.US_ASCII)) }.value
            check(query("TASKBEGIN $id ${command.length} $checksum")?.optBoolean("ok") == true)
            val chunks = command.chunked(64)
            check(query("TASKCHUNK $id 0 :${chunks[0]}")?.optBoolean("ok") == true)
            val counter = requireNotNull(ble.state.value.telemetry?.stopCounter)
            val sentAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { ble.stop(StopCallerTag.USER_STOP_BTN) }
            val end = sentAt + 5_000
            while (SystemClock.elapsedRealtime() < end &&
                !(ble.state.value.stopResult == "ACK_ACCEPTED" && (ble.state.value.telemetry?.stopCounter ?: 0) > counter)) delay(10)
            check(ble.state.value.stopResult == "ACK_ACCEPTED")
            report.put("stopSentAtMs", sentAt).put("stopAckObservedAtMs", SystemClock.elapsedRealtime()).put("chunks", chunks.size)
            for (n in 1 until chunks.size) check(query("TASKCHUNK $id $n :${chunks[n]}")?.optBoolean("ok") == true)
            val commit = query("TASKCOMMIT $id")
            report.put("commit", commit).put("goal", query("TASKSTATUS"))
            out.writeText(report.toString(2))
            check(commit?.optBoolean("ok") == false && commit.optString("result") == "STOP_FENCE")
            check(query("TASKSTATUS")?.optBoolean("active") == false)
        } finally {
            withContext(Dispatchers.Main) { ble.stop(StopCallerTag.USER_STOP_BTN) }
            delay(500)
            out.writeText(report.toString(2))
            runtime.close()
        }
    }

    @Test fun boundedTaskStopAndManualInterference() = runBlocking<Unit> {
        val i = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("wheelsLifted") == "true")
        val boot = requireNotNull(args.getString("expectedBoot")).toLong()
        val base = requireNotNull(args.getString("espUrl")).trimEnd('/')
        require(base.matches(Regex("http://192\\.168\\.137\\.[0-9]{1,3}")))
        val context = i.targetContext
        val runtime = EspDeviceTestRuntime()
        val model = runtime.open()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ble = model.espBle
        val out = File(context.filesDir, "ble-safety-${System.currentTimeMillis()}.jsonl")
        fun record(o: JSONObject) { out.appendText(o.put("androidAtMs", SystemClock.elapsedRealtime()).toString() + "\n") }
        suspend fun http(path: String): JSONObject = withContext(Dispatchers.IO) {
            val c = URL(base + path).openConnection() as HttpURLConnection
            c.connectTimeout = 1500; c.readTimeout = 1500
            try { JSONObject(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() }
        }
        suspend fun waitUntil(ms: Long, condition: suspend () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + ms
            while (!condition()) { check(SystemClock.elapsedRealtime() < end) { "DEVICE_CONDITION_TIMEOUT" }; delay(10) }
        }
        fun zero(s: JSONObject) = s.getJSONArray("pwm").let { p -> p.length() == 4 && (0..3).all { p.getInt(it) == 0 } }
        suspend fun idle() {
            val s = http("/api/status")
            check(s.getLong("boot") == boot && !s.getBoolean("fault") && !s.getBoolean("armed") && zero(s))
            check(!http("/api/goal").getBoolean("active"))
        }
        try {
            withContext(Dispatchers.Main) { model.foreground(true); model.links.setControlMode(EspControlMode.BLE_ONLY) }
            idle()
            withContext(Dispatchers.Main) { check(ble.restoreAuthorizedConnection()) }
            waitUntil(45_000) { ble.state.value.connection == "CONNECTED" }
            check(ble.state.value.telemetry?.boot == boot)
            for (loaded in listOf(false, true)) {
                repeat(3) { trial ->
                    idle()
                    var polling: Job? = null
                    val id = (SystemClock.elapsedRealtime() % 900_000_000L + 1_000_000_000L).toInt()
                    val receipt = withContext(Dispatchers.Main) { ble.submitFiniteGoal("TASK $id 1 M100/60", boot) }
                    record(JSONObject().put("type", "taskSubmit").put("loaded", loaded).put("id", id)
                        .put("state", receipt.state.name).put("reason", receipt.reason))
                    check(receipt.state == EspTaskSubmissionState.ACCEPTED) { "TASK_REFUSED:${receipt.reason}" }
                    if (loaded) {
                        polling = scope.launch { while (isActive) {
                            val began = SystemClock.elapsedRealtime()
                            val sample = ble.readNavigationOdometry(5_000)
                            record(JSONObject().put("type", "motionOdom").put("sample", sample?.raw ?: JSONObject.NULL)
                                .put("conservativeAgeMs", sample?.conservativeAgeMs))
                            delay(maxOf(1,200-(SystemClock.elapsedRealtime()-began)))
                        } }
                        delay(350)
                    }
                    var running = http("/api/status")
                    waitUntil(2_000) { running = http("/api/status"); !zero(running) }
                    val counter = running.getLong("stopCounter")
                    var wireAt: Long? = null
                    var ackAt: Long? = null
                    val ackWatch = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        ble.state.collect { state ->
                            if (state.stopResult in listOf("SENDING", "SENT_UNCONFIRMED") && wireAt == null)
                                wireAt = SystemClock.elapsedRealtime()
                            if (wireAt != null && state.stopResult == "ACK_ACCEPTED" && ackAt == null)
                                ackAt = SystemClock.elapsedRealtime()
                        }
                    }
                    val sentAt = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) { ble.stop(StopCallerTag.USER_STOP_BTN) }
                    var zeroAt: Long? = null
                    var stopped = running
                    waitUntil(5_000) {
                        stopped = http("/api/status")
                        check(stopped.getLong("boot") == boot && !stopped.getBoolean("fault"))
                        if (stopped.getLong("stopCounter") > counter && zero(stopped) && zeroAt == null)
                            zeroAt = SystemClock.elapsedRealtime()
                        ackAt != null && zeroAt != null
                    }
                    ackWatch.cancelAndJoin()
                    polling?.cancelAndJoin()
                    waitUntil(3_000) { (ble.state.value.telemetry?.stopCounter ?: 0) > counter }
                    val ackLatency = ackAt!! - sentAt
                    val zeroLatency = zeroAt!! - sentAt
                    // Recording a latency without a ceiling let a one-second-plus STOP look successful.
                    check(ackLatency <= 1_000) { "STOP ACK latency ${ackLatency}ms exceeds 1000ms" }
                    check(zeroLatency <= 1_500) { "output-zero latency ${zeroLatency}ms exceeds 1500ms" }
                    val result = withContext(Dispatchers.Main) { ble.readFiniteGoalById(id) }
                    record(JSONObject().put("type", "stop").put("loaded", loaded).put("trial", trial).put("taskId", id)
                        .put("sentAtMs", sentAt).put("wireObservedAtMs", wireAt).put("ackObservedAtMs", ackAt).put("pwmZeroObservedAtMs", zeroAt)
                        .put("ackLatencyMs", ackLatency).put("pwmZeroLatencyMs", zeroLatency)
                        .put("outputObservation", "ESP_HTTP_PWM_NOT_EXTERNAL_WHEEL_MOTION")
                        .put("beforePwm", running.getJSONArray("pwm")).put("afterPwm", stopped.getJSONArray("pwm"))
                        .put("taskResult", result ?: JSONObject.NULL))
                    check(result?.optString("reason") == "STOPPED")
                    val retry = withContext(Dispatchers.Main) { ble.submitFiniteGoal("TASK $id 1 M100/60", boot) }
                    check(retry.reason == "ALREADY_PRESENT" && !http("/api/goal").getBoolean("active"))
                    record(JSONObject().put("type", "taskIdempotentRetry").put("id", id).put("result", retry.reason))
                    withContext(Dispatchers.Main) { ble.releaseMotion() }
                    delay(700)
                }
            }
            idle()
            withContext(Dispatchers.Main) {
                check(model.prepareManualMotion())
                check(model.links.beginHold(dev.mibot.core.link.MotionIntent.Drive(60,60)))
            }
            waitUntil(5_000) { !zero(http("/api/status")) }
            val requests = (1..5).map { withContext(Dispatchers.Main) { ble.readNavigationOdometry(450) } }
            record(JSONObject().put("type", "manualHoldReadSuppression").put("requests", requests.size)
                .put("nullReads", requests.count { it == null }))
            check(requests.all { it == null })
            withContext(Dispatchers.Main) { ble.disconnect() }
            waitUntil(2_000) { zero(http("/api/status")) }
            withContext(Dispatchers.Main) { ble.connectSelected(ble.state.value.selected) }
            waitUntil(45_000) { ble.state.value.connection == "CONNECTED" }
            val observations = mutableListOf<JSONObject>()
            repeat(10) { val s = http("/api/status"); check(zero(s) && !s.getBoolean("armed")); observations += s; delay(100) }
            record(JSONObject().put("type", "reconnectNoMotionReplay").put("observations", observations.size).put("pass", true))
        } finally {
            withContext(Dispatchers.Main) { ble.stop(StopCallerTag.USER_STOP_BTN) }
            delay(500)
            scope.cancel()
            record(JSONObject().put("type", "finalState").put("status", http("/api/status"))
                .put("links", model.links.view.value.toString()).put("bleError", ble.state.value.error)
                .put("bleMotion", ble.state.value.motionResult)
                .put("linkEvents", model.journal.events.value.filter { it.module == "link" }.takeLast(20).toString()))
            runtime.close()
        }
    }
}
