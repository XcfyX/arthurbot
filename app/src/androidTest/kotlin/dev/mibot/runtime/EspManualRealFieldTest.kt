package dev.mibot.runtime

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.link.LinkPreference
import dev.mibot.core.link.MotionIntent
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.StopCallerTag
import dev.mibot.runtime.update.UpdateHealthProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Explicit supervised field runner through the same hold controller used by the manual pad. */
class EspManualRealFieldTest {
    @Test fun supervisedManualHoldAndStop() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val args = InstrumentationRegistry.getArguments()
        val rawMode = args.getString("manualMode", "PI") == "PWM"
        require(args.getString("manualMode", "PI") in listOf("PI", "PWM"))
        require(context.packageName == "dev.mibot.runtime.dlink")
        require(args.getString("fieldConfirmed") == "GROUND_SUPERVISED")
        val firmware = requireNotNull(args.getString("expectedFirmware"))
        require(firmware == EspWifiClient.MANUAL_PI_FIRMWARE)
        val boot = requireNotNull(args.getString("expectedBoot")).toLong()
        val host = requireNotNull(args.getString("host"))
        require(host.matches(Regex("192\\.168\\.[0-9]{1,3}\\.[0-9]{1,3}")))
        val trial = requireNotNull(args.getString("trial"))
        require(trial.matches(Regex("[a-z0-9-]{1,48}")))
        val rawFile = File(context.filesDir, "$trial.jsonl")
        val resultFile = File(context.filesDir, "$trial-result.json")
        check(!rawFile.exists() && !resultFile.exists())
        val raw = StringBuilder()
        val result = JSONObject().put("result", "FAIL").put("source", "REAL_MI9_MANUAL_HOLD_CONTROLLER")
            .put("mechanicalObservation", "USER_PENDING").put("firmware", firmware).put("boot", boot)
            .put("manualMode", if (rawMode) "PWM_AUTO_ARM_FRESH_PRESS" else "PI_EXPLICIT_ARM")
        fun onMain(block: () -> Unit) = instrument.runOnMainSync(block)
        fun await(ms: Long = 4000, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + ms
            while (!condition() && SystemClock.elapsedRealtime() < end) Thread.sleep(25)
            assertTrue("Manual field condition timed out", condition())
        }
        fun sample(phase: String): JSONObject {
            val call = URL("http://$host/api/status").openConnection() as HttpURLConnection
            call.connectTimeout = 1000; call.readTimeout = 1000; call.instanceFollowRedirects = false
            try {
                assertEquals(200, call.responseCode)
                val state = JSONObject(call.inputStream.bufferedReader().use { it.readText() })
                raw.append(JSONObject().put("phase", phase).put("hostMs", SystemClock.elapsedRealtime())
                    .put("state", state)).append('\n')
                assertEquals(firmware, state.getString("firmware")); assertEquals(boot, state.getLong("boot"))
                assertFalse("ESP fault", state.getBoolean("fault"))
                return state
            } finally { call.disconnect() }
        }
        fun zero(phase: String) {
            val state = sample(phase)
            assertFalse(state.getBoolean("armed"))
            assertEquals(listOf(0, 0, 0, 0), (0..3).map { state.getJSONArray("pwm").getInt(it) })
        }
        var cleanup: (() -> Unit)? = null
        try {
            assertTrue((context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive)
            assertFalse((context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked)
            await(20000) { UpdateHealthProvider.model?.get() != null }
            val model = requireNotNull(UpdateHealthProvider.model?.get())
            val client = model.esp
            fun feedback(phase: String): JSONObject {
                val packet = requireNotNull(client.controlFeedbackForDiagnostics)
                assertTrue(SystemClock.elapsedRealtime() - packet.second in 0..500)
                val state = JSONObject(packet.first)
                assertEquals(firmware, state.getString("firmware")); assertEquals(boot, state.getLong("boot"))
                assertFalse(state.getBoolean("fault"))
                raw.append(JSONObject().put("source", "MI9_AUTHENTICATED_CONTROL_FRAME").put("phase", phase)
                    .put("hostMs", SystemClock.elapsedRealtime()).put("receivedAt", packet.second).put("state", state)).append('\n')
                return state
            }
            cleanup = { onMain { model.links.endHold("field cleanup"); client.stop(StopCallerTag.USER_STOP_BTN) } }
            onMain { model.links.cancelAll("field preflight", StopCallerTag.USER_STOP_BTN); model.espBle.disconnect(); client.disconnect(); client.setManualPwmMode(rawMode) }
            await { sample("owner-release").getString("owner") == "NONE" }
            zero("preflight")
            onMain { model.links.setPreference(LinkPreference.PREFER_WIFI); client.setAutoReconnect(true); client.connect(host, client.savedToken()) }
            await(15000) { client.state.value.connection == "CONNECTED" && client.state.value.motionOwned }
            assertEquals(firmware, client.state.value.firmware); assertEquals(boot, client.state.value.boot)
            val readySession = client.state.value.session
            val readyUntil = SystemClock.elapsedRealtime() + 5000
            while (SystemClock.elapsedRealtime() < readyUntil) {
                val state = client.state.value
                assertEquals("CONNECTED", state.connection); assertEquals(readySession, state.session)
                assertTrue(state.motionOwned); assertEquals(state.session, state.ownerSession)
                assertFalse(state.armed); assertFalse(state.fault)
                assertTrue(SystemClock.elapsedRealtime() - state.receivedAt in 0..500)
                raw.append(JSONObject().put("phase", "same-session-ready").put("source", "MI9_CLIENT_STATE")
                    .put("hostMs", SystemClock.elapsedRealtime()).put("state", JSONObject()
                        .put("firmware", state.firmware).put("boot", state.boot).put("at", state.espAt)
                        .put("owner", state.owner).put("ownerSession", state.ownerSession)
                        .put("armed", state.armed).put("fault", state.fault)
                        .put("pwm", JSONArray(state.pwm)).put("counts", JSONArray(state.counts)))).append('\n')
                Thread.sleep(100)
            }
            fun enable() { if (!rawMode) { onMain { client.arm() }; await { client.state.value.motionPermit } } }
            val actions = listOf("forward" to (100 to 100), "reverse" to (-100 to -100),
                "left" to (0 to 100), "right" to (100 to 0),
                "spin-left" to (-100 to 100), "spin-right" to (100 to -100))
            val selected = args.getString("actions")?.split(',') ?: actions.map { it.first }
            require(selected.isNotEmpty() && selected.distinct().size == selected.size && selected.all { name -> actions.any { it.first == name } })
            result.put("requestedActions", JSONArray(selected)).put("onlyRequestedSubsetQualified", selected.size != actions.size)
            val receipts = JSONArray()
            for ((name, target) in actions.filter { it.first in selected }) {
                zero("$name-before")
                enable()
                val oldAck = client.lastMotionAckAtMs
                onMain { model.links.beginHold(MotionIntent.Drive(target.first, target.second)) }
                await { client.lastMotionAckAtMs > oldAck }
                val start = SystemClock.elapsedRealtime()
                var frames = 0
                while (SystemClock.elapsedRealtime() - start < 1500) {
                    val state = feedback(name)
                    assertTrue(state.getBoolean("armed"))
                    assertEquals(if (rawMode) "PWM" else "SPEED", state.getString("controlMode"))
                    val factor = if (rawMode) 1 else 15
                    val wanted = listOf(target.first * factor, target.first * factor, target.second * factor, target.second * factor)
                    assertEquals(wanted, (0..3).map { state.getJSONArray(if (rawMode) "targetPwm" else "requestedCps").getInt(it) })
                    assertEquals("WIFI", state.getString("owner"))
                    assertEquals(client.state.value.session, state.getLong("ownerSession"))
                    assertTrue(SystemClock.elapsedRealtime() - client.state.value.receivedAt in 0..500)
                    frames++; Thread.sleep(75)
                }
                onMain { model.links.endHold("operator release") }
                await { client.state.value.stopAck == "ESP_ACK_STOP" && !client.state.value.armed }
                zero("$name-release-zero")
                receipts.put(JSONObject().put("action", name).put("frames", frames).put("result", "ACK_${if (rawMode) "DRIVE" else "SPEED"}_RELEASE_STOP_ZERO"))
                Thread.sleep(2000)
                zero("$name-idle-owner-retained")
                assertEquals("WIFI", client.state.value.owner)
                assertEquals(readySession, client.state.value.session)
            }
            // STOP while the operator's gesture is still active must invalidate that press.
            enable()
            onMain { model.links.beginHold(MotionIntent.Drive(100, 100)) }
            await { client.state.value.armed && client.state.value.pwm.any { it != 0 } }
            onMain { client.stop(StopCallerTag.USER_STOP_BTN) }
            await { client.state.value.stopAck == "ESP_ACK_STOP" && !client.state.value.armed }
            Thread.sleep(500); zero("mid-stop-no-resume")
            onMain { model.links.endHold("stop observed") }
            enable()
            onMain { model.links.beginHold(MotionIntent.Drive(100, 100)) }
            await { client.state.value.armed && client.state.value.pwm.any { it != 0 } }
            onMain { Thread.sleep(350) }
            Thread.sleep(500); zero("app-stall-no-resume")
            assertFalse(client.state.value.motionPermit)
            onMain { model.links.endHold("stall observed") }
            // A transport loss during a fresh press cannot restart that press after reconnect.
            val oldSession = client.state.value.session
            enable()
            onMain { model.links.beginHold(MotionIntent.Drive(-100, -100)) }
            await { client.state.value.armed && client.state.value.pwm.any { it != 0 } }
            onMain { client.interruptConnectionForDiagnostics() }
            Thread.sleep(700); zero("disconnect-zero")
            await(15000) { client.state.value.connection == "CONNECTED" && client.state.value.session != oldSession }
            Thread.sleep(500); zero("reconnect-no-replay")
            onMain { model.links.endHold("disconnect observed") }
            result.put("actions", receipts).put("midStop", "ACK_ZERO_NO_RESUME")
                .put("appStall", "WATCHDOG_ZERO_NO_RESUME")
                .put("disconnect", "ZERO_NEW_SESSION_NO_REPLAY").put("result", "PASS")
        } catch (error: Throwable) {
            result.put("failure", error.javaClass.simpleName + ": " + error.message)
            throw error
        } finally {
            cleanup?.invoke()
            rawFile.writeText(raw.toString()); resultFile.writeText(result.toString())
        }
    }
}
