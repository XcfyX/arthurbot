package dev.mibot.core

import dev.mibot.core.ble.*
import dev.mibot.core.body.EspFreshness
import dev.mibot.core.body.EspWheel
import kotlin.test.*

/** BLE console presentation rules: motion guard, error classification, source semantics, wheel mapping. */
class BleConsoleTest {

    private fun status(
        firmware: String = "comm-1.1-test",
        source: Int = 0,
        armed: Boolean = false,
        fault: Boolean = false,
        network: Int = 1,
        bleConnections: Int = 1,
        pwm: List<Int> = listOf(10, -10, 0, 0),
        counts: List<Long> = listOf(1, 2, 3, 4),
    ) = EspBleProtocol.Status(boot = 7, session = 100, epoch = 1, at = 1_000, firmware = firmware,
        source = source, armed = armed, fault = fault, network = network, bleConnections = bleConnections,
        pwm = pwm, counts = counts)

    private fun build(
        connection: String = "CONNECTED",
        error: String = "",
        telemetry: EspBleProtocol.Status? = status(),
        receivedAt: Long = 9_900,
        now: Long = 10_000,
        stopResult: String = "NOT_SENT",
        provisionResult: String = "NOT_SENT",
        motionCapability: String = "UNSUPPORTED",
        access: String = "PROTECTED_GATT_READ_SUCCEEDED",
        bond: String = "BONDED",
        mtu: Int = 517,
    ) = BleConsoleModel.build(connection, error, bond, access, mtu, telemetry, receivedAt, now,
        stopResult, provisionResult, motionCapability)

    // ------------------------------------------------------------- motion capability guard

    @Test fun bleMotionIsAlwaysUnavailableEvenForUnknownInput() {
        assertEquals(BleMotionCapability.UNSUPPORTED, BleMotionCapability.of("UNSUPPORTED"))
        assertEquals(BleMotionCapability.UNSUPPORTED, BleMotionCapability.of(null))
        assertEquals(BleMotionCapability.UNSUPPORTED, BleMotionCapability.of("ARM"))
        assertEquals(BleMotionCapability.UNSUPPORTED, BleMotionCapability.of(""))
        assertTrue(BleMotionCapability.entries.all { !it.available }, "no BLE motion level may report available")
        assertTrue(build().motion.label.contains("禁用"))
        assertTrue(build().notes.any { it.contains("ARM/DRIVE") }, "the page must state that ARM/DRIVE are not offered")
    }

    // ------------------------------------------------------------- source semantics

    @Test fun bleSourceIsReportedWithoutInventingAnOwner() {
        assertNull(BleRules.sourceLabel(null))
        assertEquals("无主（idle）", BleRules.sourceLabel(0))
        for (occupied in 1..3) assertTrue(BleRules.sourceLabel(occupied)!!.contains("占用"))
        assertTrue(BleRules.sourceLabel(9)!!.contains("UNKNOWN"))
        // The BLE status frame has no owner field; the console must say so instead of borrowing Wi-Fi's.
        assertTrue(build().notes.any { it.contains("没有 owner 字段") || it.contains("owner 语义") })
    }

    // ------------------------------------------------------------- error classification

    @Test fun bleErrorsAreClassifiedForTheOperator() {
        assertEquals(BleErrorClass.TRANSIENT_RETRY, BleRules.classify("BLE_BUSY"))
        assertEquals(BleErrorClass.CONTROL_SESSION_ONLY, BleRules.classify("CONTROL_SESSION_LOST"))
        assertEquals(BleErrorClass.TRANSIENT_RETRY, BleRules.classify("OPERATION_TIMEOUT"))
        assertEquals(BleErrorClass.LINK_FATAL, BleRules.classify("GATT_DISCONNECTED_133"))
        assertEquals(BleErrorClass.LINK_FATAL, BleRules.classify("GATT_STATUS_5"))
        assertEquals(BleErrorClass.SETUP, BleRules.classify("MTU_247_REQUIRED"))
        assertEquals(BleErrorClass.SETUP, BleRules.classify("SERVICE_UNSUPPORTED"))
        assertEquals(BleErrorClass.AUTH, BleRules.classify("SESSION_OR_AUTH_REJECTED"))
        assertEquals(BleErrorClass.PERMISSION, BleRules.classify("BLUETOOTH_PERMISSION_REQUIRED"))
        assertEquals(BleErrorClass.INPUT, BleRules.classify("WIFI_SESSION_NOT_CLOSED"))
        assertEquals(BleErrorClass.NONE, BleRules.classify(""))
        assertEquals(BleErrorClass.UNKNOWN, BleRules.classify("SOMETHING_NEW"))
    }

    @Test fun stopReachabilityUsesLiveSessionConditionsRatherThanErrorClass() {
        fun reachable(connection: String = "CONNECTED", ready: Boolean = true,
            permission: Boolean = true, sequence: Long = 1, epoch: Long = 1, queued: Boolean = false) =
            BleRules.stopReachable(connection, ready, permission, sequence, epoch, queued)
        assertTrue(reachable())
        assertFalse(reachable(connection = "DISCONNECTED"))
        assertFalse(reachable(ready = false))
        assertFalse(reachable(permission = false))
        assertFalse(reachable(sequence = Int.MAX_VALUE.toLong()))
        assertFalse(reachable(epoch = Int.MAX_VALUE.toLong()))
        assertFalse(reachable(queued = true))
        for (error in listOf("", "BLE_BUSY", "CONTROL_SESSION_LOST")) {
            assertTrue(BleRules.error(error, reachable()).stopReachable)
            assertFalse(BleRules.error(error, false).stopReachable)
        }
        assertTrue(BleRules.explain("CONTROL_SESSION_LOST").contains("STOP"))
    }

    // ------------------------------------------------------------- freshness

    @Test fun bleFreshnessUsesTheClientWindow() {
        assertEquals(EspFreshness.UNKNOWN, BleRules.freshness(0, 10_000))
        assertEquals(EspFreshness.UNKNOWN, BleRules.freshness(9_000, 8_000))
        assertEquals(EspFreshness.FRESH, BleRules.freshness(10_000, 12_000))
        assertEquals(EspFreshness.STALE, BleRules.freshness(10_000, 12_001))
        assertEquals(2_000L, EspBleProtocol.FRESH_MS)
    }

    // ------------------------------------------------------------- assembled view

    @Test fun freshBleTelemetryShowsPerWheelValuesInContractOrder() {
        val view = build()
        assertEquals(EspFreshness.FRESH, view.freshness)
        assertTrue(view.telemetryKnown)
        assertTrue(view.protectedReadSucceeded)
        assertEquals(listOf("LF", "LR", "RF", "RR"), view.wheels.map { it.wheel.label })
        assertEquals(10, view.wheels[0].pwm)
        assertEquals(-10, view.wheels[1].pwm)
        assertEquals(4L, view.wheels[3].counts)
        assertTrue(view.wheels.all { it.known })
        assertEquals(7L, view.boot); assertEquals(100L, view.session)
        assertEquals("无主（idle）", view.sourceLabel)
        assertEquals("comm-1.1-test", view.firmware)
    }

    @Test fun staleBleTelemetryRendersUnknownRatherThanLastValue() {
        val view = build(telemetry = status(), receivedAt = 1_000, now = 10_000)
        assertEquals(EspFreshness.STALE, view.freshness)
        assertFalse(view.telemetryKnown)
        assertNull(view.firmware); assertNull(view.boot); assertNull(view.armed)
        assertTrue(view.wheels.all { it.pwm == null && it.counts == null && !it.known })
        assertTrue(view.notes.any { it.contains("不新鲜") })
    }

    @Test fun shortFramesAndFaultsAreSurfacedHonestly() {
        val view = build(telemetry = status(pwm = listOf(5), counts = listOf(9), fault = true))
        assertEquals(5, view.wheels[0].pwm, "a channel that is present is shown")
        assertNull(view.wheels[1].pwm, "a truncated frame must not be padded with invented values")
        assertNull(view.wheels[3].counts)
        assertFalse(view.wheels[1].known)
        assertEquals(true, view.fault)
        assertTrue(view.notes.any { it.contains("fault=true") })
        val lowMtu = build(mtu = 200)
        assertTrue(lowMtu.notes.any { it.contains("MTU 200") })
    }

    @Test fun errorAndStopAckAreCarriedIntoTheView() {
        val view = build(error = "CONTROL_SESSION_LOST", stopResult = "ACK_UNCONFIRMED_OR_REJECTED")
        assertTrue(view.error.isError)
        assertEquals(BleErrorClass.CONTROL_SESSION_ONLY, view.error.klass)
        assertEquals("ACK_UNCONFIRMED_OR_REJECTED", view.stopAck)
        assertFalse(build(error = "").error.isError)
    }

    @Test fun wheelMappingReturnsNullOutsideTheFrame() {
        assertNull(BleRules.wheel(EspWheel.RIGHT_REAR, listOf(1, 2, 3), listOf(1L, 2L, 3L)).counts)
        assertEquals(3, BleRules.wheel(EspWheel.RIGHT_FRONT, listOf(1, 2, 3, 4), listOf(1L, 2L, 3L, 4L)).pwm)
    }
}
