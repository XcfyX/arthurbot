package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.link.MotionIntent
import dev.mibot.runtime.esp.EspControlMode
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Opt-in supervised field check through the production gesture gate and hold controller. */
@RunWith(AndroidJUnit4::class)
class BleManualMainDeviceTest : MiBotActivityHarness() {
    @Test fun supervisedHold() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("fieldConfirmed") in listOf("WHEELS_LIFTED_SUPERVISED", "GROUND_SUPERVISED"))
        val mode = EspControlMode.valueOf(requireNotNull(args.getString("mode")))
        require(mode != EspControlMode.WIFI_ONLY)
        val duration = args.getString("durationMs", "3000").toLong()
        require(duration in 500..8000)
        val left = args.getString("left", "60").toInt()
        val right = args.getString("right", "60").toInt()
        require(left in -60..60 && right in -60..60)
        val ending = args.getString("ending", "release")
        require(ending in listOf("release", "stop", "disconnect", "stall"))
        require(ending != "disconnect" || mode == EspControlMode.BLE_ONLY)
        val file = File(ins.targetContext.filesDir, "ble-manual-main.jsonl")
        file.writeText("")
        // Telemetry comes from the BLE link itself, not from the ESP's HTTP API: the robot
        // must stay drivable when its Wi-Fi is down, which is exactly what happened when
        // the ESP rebooted mid-session and did not rejoin the hotspot.
        fun sample(phase: String, requireFresh: Boolean = false): JSONObject {
            val link = model.espBle.state.value
            val t = link.telemetry ?: error("NO_TELEMETRY")
            if (requireFresh) check(link.fresh) {
                "STALE_TELEMETRY at $phase: receivedAt=${link.receivedAt} (the comparison below would be meaningless)"
            }
            check(t.firmware == args.getString("expectedFirmware")) {
                "FIRMWARE: ${t.firmware} != ${args.getString("expectedFirmware")}"
            }
            check(!t.fault) { "ESP fault while sampling $phase" }
            val o = JSONObject().put("phase", phase)
                .put("phoneMs", SystemClock.elapsedRealtime())
                .put("receivedAt", link.receivedAt)
                .put("fresh", link.fresh)
                .put("armed", t.armed)
                .put("owner", if (t.source == 1) "BLE" else "OTHER:${t.source}")
                .put("pwm", org.json.JSONArray(t.pwm))
                .put("counts", org.json.JSONArray(t.counts))
                .put("firmware", t.firmware)
                .put("boot", t.boot)
                .put("pwmCeiling", t.manualPwmCeiling ?: -1)
                .put("enabled", t.enabled ?: false)
            file.appendText(o.toString() + "\n")
            return o
        }
        fun httpCounts(): List<Long>? {
            val base = args.getString("espUrl")?.trimEnd('/') ?: return null
            return runCatching {
                val call = URL("$base/api/status").openConnection() as HttpURLConnection
                call.connectTimeout = 1_000; call.readTimeout = 1_000; call.instanceFollowRedirects = false
                try {
                    check(call.responseCode == 200) { "HTTP ${call.responseCode}" }
                    val state = JSONObject(call.inputStream.bufferedReader().use { it.readText() })
                    (0 until state.getJSONArray("counts").length()).map { state.getJSONArray("counts").getLong(it) }
                } finally { call.disconnect() }
            }.getOrNull()
        }
        try {
            ins.runOnMainSync { model.links.setControlMode(mode) }
            waitForState(15000) { model.espBle.state.value.connection == "CONNECTED" && model.espBle.state.value.fresh }
            ins.runOnMainSync { model.emergencyStop() }
            waitForState(5000) { model.world.value.safety.stopConfirmed && model.espBle.state.value.stopResult == "ACK_ACCEPTED" }
            if (mode == EspControlMode.AUTO_BLE) waitForState(15000) { model.esp.state.value.connection == "CONNECTED" }
            // Let both links finish the preflight STOP and initial connection-parameter exchange.
            Thread.sleep(1500)
            ins.runOnMainSync {
                check(model.prepareManualMotion()) { "GATE: ${model.world.value.system} ${model.world.value.safety} ${model.espBle.state.value}" }
                check(model.links.beginHold(MotionIntent.Drive(left, right)))
            }
            // armed is asserted before the firmware has actually driven the outputs, so a
            // fresh status right after it can still show all-zero PWM. Wait for the arm
            // flag only, then judge the drive by wheel counts, which are physical feedback.
            // The STATUS pwm field reads all-zero even while the wheels are turning, so it
            // must never be the pass/fail signal.
            waitForState(5000) {
                val t = model.espBle.state.value.telemetry
                model.espBle.lastMotionAckAtMs > 0 && t?.armed == true
            }
            Thread.sleep(200)
            val countsBefore = model.espBle.state.value.telemetry?.counts
                ?: error("NO_TELEMETRY_AT_START")
            val httpBefore = httpCounts()
            val start = SystemClock.elapsedRealtime()
            var totalSamples = 0
            while (SystemClock.elapsedRealtime() - start < duration) {
                val s = sample("hold-$mode")
                totalSamples++
                check(s.getString("owner") == "BLE")
                check(s.getBoolean("armed")) { "Unexpected stop while held: $s" }
                Thread.sleep(80)
            }
            // While a hold is active the link spends its budget on DRIVE frames and stops
            // refreshing STATUS, so telemetry.counts is frozen mid-press and cannot prove
            // motion from inside the app. An independent HTTP witness is used when the ESP's
            // Wi-Fi is reachable; a BLE-only run records that travel was NOT observed.
            val httpAfter = httpCounts()
            val countsAfter = model.espBle.state.value.telemetry?.counts
                ?: error("NO_TELEMETRY_AT_END")
            val travelledMm = countsBefore.indices
                .map { kotlin.math.abs(countsAfter[it] - countsBefore[it]) * Math.PI * 43.0 / 2800.0 }
            val httpTravelledMm = httpBefore?.zip(httpAfter ?: emptyList())?.map { (a, b) ->
                kotlin.math.abs(b - a) * Math.PI * 43.0 / 2800.0
            }
            if (httpBefore != null && httpAfter != null) {
                check(httpTravelledMm != null && httpTravelledMm.any { it > 5.0 }) {                    "wheels never turned during the hold (HTTP counts ${httpBefore} -> ${httpAfter})"
                }
            }
            file.appendText(JSONObject().put("phase", "travel").put("durationMs", duration)
                .put("avgMmObservedInApp", travelledMm.average())
                .put("perWheelMm", org.json.JSONArray(travelledMm))
                .put("httpCountsBefore", httpBefore?.let { org.json.JSONArray(it) } ?: JSONObject.NULL)
                .put("httpCountsAfter", httpAfter?.let { org.json.JSONArray(it) } ?: JSONObject.NULL)
                .put("travelWitness", if (httpBefore != null && httpAfter != null) "ESP_HTTP_STATUS"
                    else "NOT_RUN_NO_HTTP_WITNESS_${mode.name}")
                .toString() + "\n")
            ins.runOnMainSync {
                when (ending) {
                    "stop" -> model.emergencyStop()
                    "disconnect" -> model.espBle.disconnect()
                    "stall" -> Thread.sleep(400)
                    else -> model.links.endHold("field release")
                }
            }
            val stopRequestedAt = SystemClock.elapsedRealtime()
            // A stop verdict needs a *fresh* post-release STATUS; the held sample is frozen and two
            // equal stale arrays prove nothing. Wait for the polling lane to resume, then compare two
            // samples whose receive timestamps both moved.
            if (ending == "disconnect") {
                waitForState(3000) { model.espBle.state.value.connection != "CONNECTED" }
                file.appendText(JSONObject().put("phase", "stopped-disconnected")
                    .put("connection", model.espBle.state.value.connection)
                    .put("verification", "NOT_RUN_NO_TELEMETRY_AFTER_DISCONNECT").toString() + "\n")
            } else {
                waitForState(5000) { model.espBle.state.value.telemetry?.armed == false }
                val stopLatencyMs = SystemClock.elapsedRealtime() - stopRequestedAt
                check(stopLatencyMs <= 1_500) { "stop latency ${stopLatencyMs}ms exceeds 1500ms" }
                waitForState(5000) { model.espBle.state.value.fresh }
                Thread.sleep(250)
                val settled = sample("stopped", requireFresh = true)
                val settledCounts = model.espBle.state.value.telemetry!!.counts.toList()
                val settledAt = model.espBle.state.value.receivedAt
                Thread.sleep(500)
                waitForState(5000) { model.espBle.state.value.receivedAt > settledAt }
                val afterwards = sample("after500ms", requireFresh = true)
                val afterwardsCounts = model.espBle.state.value.telemetry!!.counts.toList()
                file.appendText(JSONObject().put("phase", "settled")
                    .put("atStop", org.json.JSONArray(settledCounts))
                    .put("after500ms", org.json.JSONArray(afterwardsCounts))
                    .put("stoppedReceivedAt", settledAt)
                    .put("afterReceivedAt", model.espBle.state.value.receivedAt).toString() + "\n")
                check(settledCounts == afterwardsCounts) {
                    "wheels still turning after release: $settledCounts -> $afterwardsCounts"
                }
            }
        } finally {
            ins.runOnMainSync { model.links.endHold("field cleanup"); model.stop() }
        }
    }
}
