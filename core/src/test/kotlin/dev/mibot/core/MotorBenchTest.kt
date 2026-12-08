package dev.mibot.core

import dev.mibot.core.usb.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class MotorBenchTest {
    private class Port : DiagnosticSerialPort {
        val writes = mutableListOf<String>()
        var response: ByteArray? = null
        var onRead: (() -> Unit)? = null
        var closed = false
        var enabled = true
        var malformed = false
        var replyEpochDelta = 0
        var readErrorOnce = false
        /** What the firmware answers CLEARSTOP: STOPCLEARED / NO_LATCH / a refusal, or null = no reply. */
        var clearStopReason: String? = "STOPCLEARED"
        var clearStopOk = true
        override fun write(bytes: ByteArray, timeoutMs: Int) {
            assertTrue(timeoutMs <= 100)
            val line = bytes.toString(Charsets.US_ASCII).trim()
            writes += line
            val p = line.split(' ')
            response = if (p[0] == "M1") {
                val left = if (p[4] == "DRIVE") p[5] else "0"
                val right = if (p[4] == "DRIVE") p[6] else "0"
                if (malformed) "M1 ${p[1]} ${p[2]} ${p[3]} OK DRIVE -2147483648 0 1\n".toByteArray()
                else {
                    val hard = if (p[4] == "CLEARSTOP") clearStopReason else p[4]
                    if (hard == null) null
                    else {
                        val ok = !(p[4] == "CLEARSTOP") || clearStopOk
                        ("M1 ${p[1]} ${p[2].toInt() + replyEpochDelta} ${p[3]} ${if (ok) "OK" else "ERR"} " +
                            "$hard $left $right ${if (enabled) 1 else 0}\n").toByteArray()
                    }
                }
            } else null
        }
        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            assertTrue(timeoutMs <= 20)
            onRead?.also { onRead = null }?.invoke()
            if (readErrorOnce) { readErrorOnce = false; throw java.io.IOException("old request error raced STOP") }
            val r = response ?: return 0
            response = null; r.copyInto(buffer); return r.size
        }
        override fun close() { closed = true }
    }
    private class Adapter(val port: Port = Port()) : DiagnosticSerialAdapter {
        override fun discover() = SerialDevice("test",1,2,true)
        override suspend fun authorize(device: SerialDevice) = true
        override fun open(device: SerialDevice) = port
    }
    @Test fun backgroundDisconnectStopsOnlyWhenManualControlIsLive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val idleAdapter = Adapter()
        val idleUsb = DiagnosticLink(idleAdapter, dispatcher)
        assertTrue(idleUsb.connect())
        val idle = MotorBenchSkills(idleUsb, true, dispatcher, { 7 })
        idle.handshake()!!.join()
        val before = idleAdapter.port.writes.size
        idle.disconnectForBackground(); runCurrent()
        assertFalse(idleAdapter.port.writes.drop(before).any { " STOP" in it })

        val activeAdapter = Adapter()
        val activeUsb = DiagnosticLink(activeAdapter, dispatcher)
        assertTrue(activeUsb.connect())
        val active = MotorBenchSkills(activeUsb, true, dispatcher, { 8 })
        active.handshake()!!.join(); active.arm()!!.join()
        val armedBefore = activeAdapter.port.writes.size
        active.disconnectForBackground(); runCurrent()
        assertFalse(activeAdapter.port.writes.drop(armedBefore).any { " STOP" in it })

        val driveAdapter = Adapter()
        val driveUsb = DiagnosticLink(driveAdapter, dispatcher)
        assertTrue(driveUsb.connect())
        val driving = MotorBenchSkills(driveUsb, true, dispatcher, { 9 })
        driving.handshake()!!.join(); driving.arm()!!.join(); driving.drive(MotorAction.FORWARD)!!.join()
        val driveBefore = driveAdapter.port.writes.size
        driving.disconnectForBackground(); runCurrent()
        assertTrue(driveAdapter.port.writes.drop(driveBefore).any { " STOP" in it })
    }
    @Test fun calibrationAndProtocolRejectInvalidNumbers() {
        assertEquals(-20 to 20, MotorCalibration(10,64,20,invertLeft=true).outputs(MotorAction.FORWARD))
        assertEquals(0 to 0, MotorCalibration(0,64,20).outputs(MotorAction.FORWARD))
        assertFailsWith<IllegalArgumentException> { MotorCalibration(70,64).outputs(MotorAction.FORWARD) }
        assertFailsWith<IllegalArgumentException> { MotorCalibration(30,64,65).validate() }
        assertFailsWith<IllegalArgumentException> { MotorReply.parse("M1 7 1 1 OK DRIVE -2147483648 0 1") }
        assertFailsWith<IllegalArgumentException> { MotorReply.parse("M1 7 1 1 OK DRIVE 0 0 2") }
    }
    @Test fun defaultAuditGateAndDisabledFirmwareNeverDrive() = runTest {
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher)
        assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, false, dispatcher, { 7 })
        bench.handshake()!!.join(); bench.arm(); bench.drive(MotorAction.FORWARD); runCurrent()
        assertFalse(bench.state.value.armed)
        assertFalse(adapter.port.writes.any { "DRIVE" in it })
        bench.close(); runCurrent(); assertTrue(adapter.port.closed)
    }

    /**
     * The firmware's own enable flag is a separate interlock from the bench's audit gate: even with an
     * audit-approved bench, a board that answers `enabled=0` must never receive a DRIVE frame. The old
     * "disabled firmware" test never set [Port.enabled] to false, so this path was not exercised at all.
     */
    @Test fun firmwareDisabledFlagAloneBlocksArmAndDrive() = runTest {
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        adapter.port.enabled = false
        val usb = DiagnosticLink(adapter, dispatcher)
        assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
        bench.handshake()!!.join()
        // The handshake succeeded, but the board reported its outputs disabled in the same reply.
        assertTrue(bench.state.value.ready)
        assertEquals(false, bench.state.value.latest?.enabled)
        assertNull(bench.arm(), "an enabled=false board must refuse ARM even for an audit-approved bench")
        runCurrent(); assertFalse(bench.state.value.armed)
        assertNull(bench.drive(MotorAction.FORWARD), "an unarmed bench must refuse DRIVE")
        runCurrent()
        assertFalse(adapter.port.writes.any { " DRIVE" in it },
            "firmware disabled must never receive a DRIVE frame: ${adapter.port.writes}")
        bench.close(); runCurrent()
    }
    @Test fun allActionsSinglePulseAndExplicitStopFence() = runTest {
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
        bench.handshake()!!.join(); assertTrue(bench.state.value.ready)
        for (action in MotorAction.entries) {
            bench.arm()!!.join(); assertTrue(bench.state.value.armed)
            bench.drive(action)!!.join(); assertFalse(bench.state.value.armed)
            assertNull(bench.drive(action)) // cannot repeat without explicit stop/arm
            assertEquals(action.left * 30, bench.state.value.latest!!.left)
            assertEquals(action.right * 30, bench.state.value.latest!!.right)
        }
        bench.emergencyStop(); runCurrent(); assertNull(bench.arm())
        bench.handshake()!!.join(); assertNull(bench.arm()) // reconnect/HELLO cannot clear local emergency
        bench.acknowledgeEmergency(); runCurrent(); bench.arm()!!.join()
        bench.stop()!!.join(); assertFalse(bench.state.value.armed)
        assertEquals(0, bench.state.value.latest!!.left)
        bench.close(); runCurrent()
    }
    @Test fun stopPreemptsPendingAckAndQueuedMotionCannotRevive() = runTest {
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
        bench.handshake()!!.join(); bench.arm()!!.join()
        adapter.port.onRead = { bench.stop(); adapter.port.readErrorOnce = true }
        bench.drive(MotorAction.FORWARD)!!.join(); runCurrent()
        assertFalse(bench.state.value.armed)
        assertEquals("STOP", bench.state.value.latest!!.reason)
        assertTrue(usb.state.value.portOpen)
        assertTrue(adapter.port.writes.last().endsWith("STOP"))
        bench.arm()!!.join()
        val before = adapter.port.writes.size
        bench.drive(MotorAction.FORWARD); bench.stop()!!.join(); runCurrent()
        assertFalse(adapter.port.writes.drop(before).any { "DRIVE" in it })
        bench.close(); runCurrent()
    }
    @Test fun invalidReplyAndEpochNeverAuthorizeMovement() = runTest {
        for (malformed in listOf(false,true)) {
            val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
            val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
            val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
            if (malformed) adapter.port.malformed = true else adapter.port.replyEpochDelta = 1
            bench.handshake()!!.join(); runCurrent()
            assertFalse(bench.state.value.ready); assertFalse(bench.state.value.armed)
            assertFalse(usb.state.value.portOpen)
            bench.close(); runCurrent()
        }
    }
    @Test fun configurationDisconnectAndCloseFenceWithoutOwnerScope() = runTest {
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
        bench.handshake()!!.join(); bench.arm()!!.join()
        bench.configure(MotorCalibration(25)); runCurrent(); assertFalse(bench.state.value.armed)
        bench.disconnect(); runCurrent()
        assertFalse(usb.state.value.portOpen); assertTrue(adapter.port.closed)
        assertFalse(bench.state.value.ready)
        bench.close(); runCurrent()
    }

    @Test fun anUnconfirmedClearStopCannotLiftTheLocalEmergencyLatch() = runTest {
        // B1b-04: the local latch mirrors the firmware latch. "We asked" is not "it is clear", so a
        // refused/absent CLEARSTOP answer must leave ARM refused.
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 })
        bench.handshake()!!.join()
        bench.emergencyStop(); runCurrent()
        assertNull(bench.arm())
        adapter.port.clearStopOk = false
        adapter.port.clearStopReason = "STOP_LATCH_HELD"
        bench.acknowledgeEmergency(); runCurrent()
        assertTrue(usb.state.value.portOpen, "firmware refused the release")
        assertNull(bench.arm(), "the local latch must follow the firmware, not the request")
        adapter.port.clearStopOk = true
        adapter.port.clearStopReason = "STOPCLEARED"
        bench.acknowledgeEmergency(); runCurrent()
        bench.arm()!!.join()
        assertTrue(bench.state.value.armed)
        bench.close(); runCurrent()
    }

    @Test fun armRefusesAStaleFirmwareStateUntilItIsRefreshed() = runTest {
        // B1b-05: `latest.enabled` alone can be arbitrarily old; ARM must not treat that as current
        // firmware permission.
        val adapter = Adapter(); val dispatcher = StandardTestDispatcher(testScheduler)
        val usb = DiagnosticLink(adapter, dispatcher); assertTrue(usb.connect())
        var now = 1_000_000_000L
        val bench = MotorBenchSkills(usb, true, dispatcher, { 7 }, { now })
        bench.handshake()!!.join()
        assertTrue(bench.state.value.ready)
        now += 3_000_000_000L // 3 s, past the 2 s reply freshness window
        assertNull(bench.arm())
        assertTrue(bench.state.value.message.contains("过期"))
        bench.status()!!.join()
        bench.arm()!!.join()
        assertTrue(bench.state.value.armed)
        bench.close(); runCurrent()
    }
}
