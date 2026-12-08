package dev.mibot.runtime

import android.os.SystemClock
import android.os.PowerManager
import android.app.KeyguardManager
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.update.UpdateHealthProvider
import dev.mibot.runtime.esp.StopCallerTag
import dev.mibot.core.body.EspLocalEndpoint
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Explicit existing-App field qualification. Never ARM, DRIVE, flash or infer motion acceptance. */
class EspWifiRealFieldTest {
    @Test fun qualifyExistingWifiWithoutMotion() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val args = InstrumentationRegistry.getArguments()
        require(context.packageName == "dev.mibot.runtime.dlink")
        val host = requireNotNull(args.getString("host"))
        require(host.matches(Regex("192\\.168\\.[0-9]{1,3}\\.[0-9]{1,3}")) &&
            EspLocalEndpoint.parse(host, "field-validation") != null)
        val firmware = requireNotNull(args.getString("expectedFirmware"))
        val boot = requireNotNull(args.getString("expectedBoot")).toLong()
        val duration = requireNotNull(args.getString("durationMs")).toLong()
        require(duration in setOf(5000L, 60000L, 120000L))
        val label = requireNotNull(args.getString("trial"))
        require(label.matches(Regex("[a-z0-9-]{1,48}")))
        val rawFile = File(context.filesDir, "$label.jsonl")
        val resultFile = File(context.filesDir, "$label-result.json")
        check(!rawFile.exists() && !resultFile.exists())
        val report = JSONObject().put("result", "FAIL").put("source", "REAL_MI9_EXISTING_WIFI_CLIENT")
            .put("host", host).put("durationMs", duration).put("motion", "NOT_RUN")
        val raw = StringBuilder()
        var failure: String? = null
        fun onMain(block: () -> Unit) = instrument.runOnMainSync(block)
        fun waitFor(ms: Long, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + ms
            while (!condition() && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
            assertTrue("Condition timed out", condition())
        }
        fun http(phase: String): JSONObject {
            val call = URL("http://$host/api/status").openConnection() as HttpURLConnection
            call.connectTimeout = 3000; call.readTimeout = 3000; call.instanceFollowRedirects = false
            try {
                assertEquals(200, call.responseCode)
                val state = JSONObject(call.inputStream.bufferedReader().use { it.readText() })
                raw.append(JSONObject().put("source", "ESP_HTTP").put("phase", phase)
                    .put("hostMs", SystemClock.elapsedRealtime()).put("state", state)).append('\n')
                assertEquals(firmware, state.getString("firmware")); assertEquals(boot, state.getLong("boot"))
                assertFalse(state.getBoolean("armed")); assertFalse(state.getBoolean("fault"))
                assertEquals(listOf(0,0,0,0), (0..3).map { state.getJSONArray("pwm").getInt(it) })
                return state
            } finally { call.disconnect() }
        }
        var cleanup: (() -> Unit)? = null
        try {
            assertTrue("Mi9 screen must be awake", (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive)
            assertFalse("Unlock Mi9 normally before qualification", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
            http("preflight")
            waitFor(20000) { UpdateHealthProvider.model?.get() != null }
            val model = requireNotNull(UpdateHealthProvider.model?.get())
            val client = model.esp
            cleanup = { onMain { client.disconnect() } }
            onMain { model.links.cancelAll("non-motion qualification", StopCallerTag.USER_STOP_BTN); model.espBle.disconnect(); client.disconnect() }
            waitFor(4000) { http("owner-release").getString("owner") == "NONE" }
            onMain { client.setAutoReconnect(true); client.connect(host, client.savedToken()) }
            fun record(phase: String): JSONObject {
                val s = client.state.value
                return JSONObject().put("source", "MI9_CLIENT_STATE").put("phase", phase)
                    .put("hostMs", SystemClock.elapsedRealtime()).put("connection", s.connection)
                    .put("error", s.error).put("socketFailure", s.socketFailure).put("firmware", s.firmware).put("boot", s.boot)
                    .put("session", s.session).put("epoch", s.espEpoch).put("ownerSession", s.ownerSession)
                    .put("owner", s.owner).put("motionOwned", s.motionOwned).put("motionPermit", s.motionPermit)
                    .put("armed", s.armed).put("fault", s.fault).put("enabled", s.enabled)
                    .put("pwm", JSONArray(s.pwm)).put("counts", JSONArray(s.counts)).put("deviceAt", s.espAt)
                    .put("receivedAt", s.receivedAt).put("ackAt", s.controlAckAtMs).put("samples", s.samples)
                    .put("reconnectAttempts", s.reconnectAttempts).put("stopAck", s.stopAck)
                    .also { raw.append(it).append('\n') }
            }
            val deadline = SystemClock.elapsedRealtime() + 15000
            while (SystemClock.elapsedRealtime() < deadline) {
                record("connect")
                if (client.state.value.connection == "CONNECTED" && client.state.value.receivedAt > 0 && client.state.value.motionOwned) break
                Thread.sleep(100)
            }
            val initial = client.state.value
            report.put("initialSession", initial.session)
            assertEquals("CONNECTED", initial.connection)
            assertEquals(firmware, initial.firmware); assertEquals(boot, initial.boot)
            assertTrue(initial.session > 0)
            val sessions = mutableSetOf<Long>()
            var maxAge = 0L
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < duration) {
                record("window")
                val s = client.state.value
                sessions += s.session
                val age = SystemClock.elapsedRealtime() - s.receivedAt
                maxAge = maxOf(maxAge, age)
                assertEquals("CONNECTED", s.connection); assertEquals(initial.session, s.session)
                assertEquals(firmware, s.firmware); assertEquals(boot, s.boot)
                assertTrue("Telemetry stale", age in 0..2000)
                assertFalse(s.armed); assertFalse(s.fault); assertFalse(s.motionPermit)
                assertTrue("Owner not acknowledged", s.motionOwned)
                assertEquals("WIFI", s.owner); assertEquals(s.session, s.ownerSession)
                assertEquals(listOf(0,0,0,0), s.pwm); assertEquals(4, s.counts.size)
                Thread.sleep(100)
            }
            report.put("sessions", JSONArray(sessions.toList())).put("maxStatusAgeMs", maxAge)
            onMain { client.query() }
            waitFor(3000) { client.state.value.statusResult == "ESP_ACK_STATUS" }
            onMain { client.stop(StopCallerTag.USER_STOP_BTN) }
            waitFor(3000) { client.state.value.stopAck == "ESP_ACK_STOP" }
            record("stop-ack"); http("after-stop")
            val oldSession = client.state.value.session
            onMain { client.interruptConnectionForDiagnostics() }
            record("interruption")
            waitFor(15000) { client.state.value.connection == "CONNECTED" && client.state.value.receivedAt > 0 && client.state.value.session != oldSession }
            report.put("restoredSession", client.state.value.session)
            record("reconnected")
            assertFalse(client.state.value.motionPermit); assertFalse(client.state.value.armed)
            assertEquals(listOf(0,0,0,0), client.state.value.pwm)
            assertEquals(boot, client.state.value.boot)
            http("after-reconnect")
            report.put("STOP", "ACK_AND_ZERO_STATUS").put("reconnect", "NEW_SESSION_NO_ARM").put("result", "PASS")
        } catch (error: Throwable) {
            failure = error.javaClass.simpleName + ": " + error.message
            throw error
        } finally {
            report.put("failure", failure ?: JSONObject.NULL)
            rawFile.writeText(raw.toString()); resultFile.writeText(report.toString())
            cleanup?.invoke()
        }
    }
}
