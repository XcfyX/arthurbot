package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Explicit field recovery for the existing isolated App; never arms, drives or flashes. */
class EspNonMotionRecoveryTest {
    @Test fun authenticatedStatusAndOptionalPcProvisioning() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val args = InstrumentationRegistry.getArguments()
        require(context.packageName == "dev.mibot.runtime.dlink")
        val expectedFirmware = requireNotNull(args.getString("expectedFirmware"))
        val expectedBoot = requireNotNull(args.getString("expectedBoot")).toLong()
        val address = requireNotNull(args.getString("expectedAddress"))
        val operation = args.getString("operation") ?: "inspect"
        require(operation in setOf("inspect", "provisionPc"))
        val report = JSONObject().put("scope", "REAL_MI9_ESP_NON_MOTION")
            .put("operation", operation).put("motion", "NOT_REQUESTED").put("result", "FAIL")
        val secretFile = File(context.filesDir, "p0-network-private.json")
        fun waitFor(ms: Long, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + ms
            while (!condition() && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
            assertTrue("Condition timed out", condition())
        }
        try {
            // Reuse the host-launched App, as EspBleRealFieldTest does; no second lifecycle.
            run {
                waitFor(20000) { dev.mibot.runtime.update.UpdateHealthProvider.model?.get() != null }
                val model = requireNotNull(dev.mibot.runtime.update.UpdateHealthProvider.model?.get())
                val client = model.espBle
                fun onMain(block: () -> Unit) = instrument.runOnMainSync(block)
                fun safeStatus(): JSONObject {
                    val state = client.state.value
                    val frame = requireNotNull(state.telemetry)
                    assertEquals("CONNECTED", state.connection)
                    assertEquals(expectedFirmware, frame.firmware)
                    assertEquals(expectedBoot, frame.boot)
                    assertTrue(SystemClock.elapsedRealtime() - state.receivedAt in 0..2500)
                    assertFalse(frame.armed)
                    // enabled is hardware availability; armed and PWM are the motion gates.
                    assertFalse(frame.fault)
                    assertEquals(listOf(0, 0, 0, 0), frame.pwm)
                    return JSONObject().put("firmware", frame.firmware).put("boot", frame.boot)
                        .put("session", frame.session).put("epoch", frame.epoch).put("source", frame.source)
                        .put("network", frame.network).put("armed", frame.armed).put("enabled", frame.enabled ?: JSONObject.NULL)
                        .put("fault", frame.fault).put("pwm", org.json.JSONArray(frame.pwm)).put("mtu", state.mtu)
                }
                try {
                    onMain { model.esp.disconnect(); client.disconnect(); client.scan() }
                    waitFor(15000) { client.state.value.devices.any { it.address == address } }
                    val device = client.state.value.devices.single { it.address == address }
                    assertTrue("System pairing required", device.bonded)
                    onMain { client.stopScan(); client.select(address); client.connectSelected() }
                    waitFor(45000) { client.state.value.connection == "CONNECTED" && client.state.value.telemetry != null }
                    report.put("before", safeStatus())
                    if (operation == "provisionPc") {
                        val config = JSONObject(secretFile.readText())
                        val ssid = config.getString("ssid")
                        val password = config.getString("password")
                        require(ssid.toByteArray().size in 1..32 && password.toByteArray().size in 8..63)
                        onMain { client.provision("PC", ssid, password) }
                        waitFor(15000) { client.state.value.provisionResult !in setOf("NOT_SENT", "SENDING", "SENT_UNCONFIRMED") }
                        report.put("provisionReceipt", client.state.value.provisionResult)
                        assertEquals("QUEUED_ASSOCIATION_UNVERIFIED", client.state.value.provisionResult)
                        report.put("configurationApplied", "NOT_INFERRED_FROM_QUEUE_RECEIPT")
                    }
                    report.put("result", "PASS")
                } finally {
                    report.put("lastConnection", client.state.value.connection).put("lastError", client.state.value.error)
                    onMain { client.disconnect(); client.stopScan() }
                }
            }
        } finally {
            if (operation == "provisionPc" && secretFile.exists()) check(secretFile.delete())
            File(context.filesDir, "p0-recovery-real.json").writeText(report.toString())
        }
    }
}
