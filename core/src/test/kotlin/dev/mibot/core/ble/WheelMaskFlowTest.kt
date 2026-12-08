package dev.mibot.core.ble

import kotlinx.coroutines.test.runTest
import kotlin.test.*
import org.junit.Test

/**
 * The BLE WHEELMASK choreography pinned against a fake ESP.
 *
 * The fake implements the parts of `Safety.h` / `BleRemote.h` this flow depends on: the BLE layer's
 * nonce check, HELLO's arbitration (OWNER_BUSY / OWNER_ACTIVE / RETIRED_SESSION), HELLO overwriting
 * the safety epoch, WHEELMASK's session/epoch/sequence gate plus TARGET_ACTIVE, and RELEASE retiring
 * the nonce and clearing the session. It deliberately does not model motion.
 */
class WheelMaskFlowTest {
    private class Esp(var nonce: Long = 41, var epoch: Long = 0) {
        /** `session_ != 0`: the controller has an owner. */
        var held = false
        /** `retired_[1]`: the current nonce was retired by the controller after an idle window. */
        var retiredNonce = 0L
        /** Another transport owns the controller session. */
        var foreignOwner = false
        /** A live manual lease: HELLO must answer OWNER_ACTIVE. */
        var liveLease = false
        /** A running finite goal: WHEELMASK must answer TARGET_ACTIVE. */
        var goalActive = false
        var mask = 0
        /** Old firmware: the STATUS frame has no wheelMask field at all. */
        var reportsMask = true
        var seq = 0L
        var at = 0L
        var renewals = 0
        val frames = mutableListOf<String>()

        /** The BLE layer hands out a fresh nonce for one the controller retired. */
        fun renew(): Long { nonce += 1; renewals++; retiredNonce = 0; seq = 0; return nonce }

        private fun json(epoch: Long, seq: Long, ok: Boolean, result: String): String =
            """{"protocol":"ESP-COMM/1.1","boot":1,"session":$nonce,"epoch":$epoch,"seq":$seq,"at":${++at},"ok":$ok,"result":"$result"}"""

        fun handle(text: String): String {
            frames += text
            val t = text.split(' ')
            require(t.size >= 5 && t[0] == "W1") { "not a W1 frame: $text" }
            val sid = t[1].toLong()
            val e = t[2].toLong()
            val q = t[3].toLong()
            // BleRemote refuses a frame whose session is not this central's nonce.
            if (sid != nonce) return json(0, 0, false, "SESSION")
            when (t[4]) {
                "HELLO" -> {
                    if (sid == retiredNonce) return json(e, q, false, "RETIRED_SESSION")
                    if (foreignOwner) return json(e, q, false, "OWNER_BUSY")
                    if (liveLease) return json(e, q, false, "OWNER_ACTIVE")
                    held = true
                    // Safety.h: session_=s; epoch_=e — the firmware copies the stated epoch.
                    epoch = e
                    seq = q
                    return json(e, q, true, "HELLO")
                }
                "WHEELMASK" -> {
                    if (!held) return json(e, q, false, "SESSION")
                    if (e != epoch || q <= seq) return json(e, q, false, "STALE")
                    seq = q
                    if (goalActive) return json(epoch, q, false, "TARGET_ACTIVE")
                    mask = tokenMask(t[5])
                    return json(epoch, q, true, "WHEELMASK")
                }
                "RELEASE" -> {
                    if (!held) return json(e, q, false, "SESSION")
                    if (e != epoch || q <= seq) return json(epoch, q, false, "STALE")
                    seq = q
                    // release(): retire this nonce, drop the session, zero the epoch.
                    retiredNonce = sid; held = false; epoch = 0; seq = 0
                    return json(0, q, true, "RELEASE")
                }
                else -> return json(epoch, q, false, "RANGE_OR_COMMAND")
            }
        }

        private fun tokenMask(token: String): Int = when (token) {
            "NONE" -> 0
            "LF" -> 1
            "LR" -> 2
            "RF" -> 4
            "RR" -> 8
            "ALL" -> 15
            else -> token.toInt()
        }
    }

    /** Transport side: nonce/epoch/sequence ownership plus the observable App state. */
    private class Harness(val esp: Esp) {
        var linkSession = EspBleProtocol.Session(1, esp.nonce, 1)
        var epoch = 1L
        var sequence = 0L
        var control = false
        var owned = false
        var pending: Int? = null
        var result = WheelMaskFlow.NOT_SENT
        var stopQueued = false
        var connected = true
        var telemetry: Long? = null
        var statusReads = 0
        var corruptMaskReply = false
        /** Runs after a frame is answered, to move the world underneath the flow. */
        var afterFrame: ((String) -> Unit)? = null
        val sent = mutableListOf<String>()
        val verbs get() = sent.map { it.split(' ')[4] }

        /** Mirrors EspBleClient.readStatus(): fold the frame in and let only a match confirm. */
        suspend fun readBack() {
            statusReads++
            telemetry = esp.epoch
            val reported = if (esp.reportsMask) esp.mask else null
            if (WheelMaskFlow.confirmed(pending, reported)) {
                pending = null
                result = WheelMaskFlow.OK
            }
        }

        val link = object : WheelMaskFlow.Link {
            override fun session() = linkSession
            override fun epoch() = epoch
            override fun setEpoch(value: Long) { epoch = value }
            override fun nextSequence(): Long { check(sequence < Int.MAX_VALUE); return ++sequence }
            override fun holdsControl() = control
            override fun setControlSession(value: Boolean) { control = value }
            override fun setMotionOwned(value: Boolean) { owned = value }
            override fun telemetryEpoch(): Long? = telemetry
            override fun stopQueued() = stopQueued
            override fun connected() = connected
            override fun setPendingWheelMask(value: Int?) { pending = value }
            override fun setResult(value: String) { result = value }
            override suspend fun readStatus() = readBack()
            override suspend fun transmit(frame: ByteArray, sequence: Long): ByteArray {
                val text = frame.toString(Charsets.UTF_8)
                sent += text
                val reply = if (corruptMaskReply && " WHEELMASK " in text) {
                    // A truncated/unparseable ACK (seq 0, epoch 0) is not this frame's receipt.
                    """{"protocol":"ESP-COMM/1.1","boot":1,"session":${linkSession.session},"epoch":0,"seq":0,"at":9,"ok":true,"result":"WHEELMASK"}"""
                } else esp.handle(text)
                afterFrame?.invoke(text)
                return reply.toByteArray(Charsets.UTF_8)
            }
            override suspend fun renewSession() {
                val renewed = esp.renew()
                linkSession = EspBleProtocol.Session(1, renewed, 1)
                sequence = 0
                control = false
                owned = false
            }
        }

        suspend fun configure(mask: Int, token: String) = WheelMaskFlow.configure(mask, token, link)
    }

    @Test fun idleSwitchTakesTheSessionWithoutDowngradingTheEpoch() = runTest {
        val esp = Esp(epoch = 7)
        val wire = Harness(esp)
        wire.configure(1, "LF")

        // Exactly three control frames, and the HELLO states the firmware's own epoch (7), not the
        // client's local default of 1; the sequence is allocated inside the flow, not before it.
        assertEquals(listOf("W1 41 7 1 HELLO", "W1 41 7 2 WHEELMASK LF", "W1 41 7 3 RELEASE"), wire.sent)
        assertEquals(7L, wire.epoch, "the safety epoch only ever moves up")
        assertEquals(1, esp.mask)
        assertEquals(WheelMaskFlow.OK, wire.result, "a STATUS readback that matches turns the receipt into OK")
        assertNull(wire.pending)
        assertFalse(wire.control, "configuring a mask is not driving: no control session is claimed")
        assertFalse(wire.owned, "and no motion ownership either")
        assertTrue(wire.statusReads >= 2, "HELLO needed the real epoch and the ACK must be read back")
        assertFalse(esp.held, "the session is handed back instead of locking the Wi-Fi console out")
    }

    @Test fun retiredNonceIsRenewedAndTheHelloIsReplayed() = runTest {
        val esp = Esp(epoch = 7).also { it.retiredNonce = 41 }
        val wire = Harness(esp)
        wire.configure(1, "LF")

        assertEquals(1, esp.renewals)
        val hellos = wire.sent.filter { " HELLO" in it }
        assertEquals(2, hellos.size, "one refused HELLO and exactly one replay")
        assertTrue(hellos[1].startsWith("W1 42 7 1 HELLO"), "replay uses the renewed nonce and a fresh sequence")
        assertEquals(listOf("HELLO", "HELLO", "WHEELMASK", "RELEASE"), wire.verbs)
        assertEquals(WheelMaskFlow.OK, wire.result)
    }

    @Test fun aHeldSessionThatWasRetiredIsRetakenOnceBeforeTheRetry() = runTest {
        val esp = Esp(epoch = 7)
        val wire = Harness(esp).also { it.control = true; it.owned = true }
        wire.configure(1, "LF")

        // No HELLO first: the client believed it owned the session. The refusal is a stale owner,
        // so the session is taken explicitly and the command is retried exactly once.
        assertEquals(listOf("WHEELMASK", "HELLO", "WHEELMASK", "RELEASE"), wire.verbs)
        assertEquals(WheelMaskFlow.OK, wire.result)
        assertFalse(wire.control)
        assertFalse(wire.owned)
    }

    @Test fun ownerBusyIsRefusedHonestlyAndNeverEscalatesToTakeover() = runTest {
        val esp = Esp(epoch = 7).also { it.foreignOwner = true }
        val wire = Harness(esp)
        wire.configure(1, "LF")

        assertEquals(listOf("HELLO"), wire.verbs, "no TAKEOVER, no WHEELMASK, no RELEASE")
        assertEquals("WHEELMASK_REJECTED:OWNER_BUSY", wire.result)
        assertNull(wire.pending)
        assertTrue(wire.statusReads > 0, "the refusal is followed by a read of the real state")
        assertEquals(7L, esp.epoch, "a refused HELLO must not move the safety epoch")
    }

    @Test fun ownerActiveIsReportedByItsFirmwareName() = runTest {
        val wire = Harness(Esp(epoch = 7).also { it.liveLease = true })
        wire.configure(1, "LF")
        assertEquals("WHEELMASK_REJECTED:OWNER_ACTIVE", wire.result)
        assertEquals(listOf("HELLO"), wire.verbs)
    }

    @Test fun hardwareFaultRefusalIsReportedByItsFirmwareName() = runTest {
        val wire = Harness(Esp(epoch = 7))
        val link = object : WheelMaskFlow.Link by wire.link {
            override suspend fun transmit(frame: ByteArray, sequence: Long): ByteArray {
                wire.sent += frame.toString(Charsets.UTF_8)
                return """{"protocol":"ESP-COMM/1.1","boot":1,"session":41,"epoch":7,"seq":$sequence,"at":1,"ok":false,"result":"HARDWARE_FAULT"}""".toByteArray()
            }
        }
        WheelMaskFlow.configure(1, "LF", link)
        assertEquals("WHEELMASK_REJECTED:HARDWARE_FAULT", wire.result)
        assertEquals(listOf("HELLO"), wire.verbs)
        assertTrue(wire.statusReads > 0)
    }

    @Test fun aRunningFiniteGoalIsRefusedAndTheSessionIsStillReturned() = runTest {
        val esp = Esp(epoch = 7).also { it.goalActive = true }
        val wire = Harness(esp)
        wire.configure(1, "LF")

        assertEquals(listOf("HELLO", "WHEELMASK", "RELEASE"), wire.verbs)
        assertEquals("WHEELMASK_REJECTED:TARGET_ACTIVE", wire.result)
        assertNull(wire.pending, "a refusal must not leave a value waiting to be confirmed")
        assertEquals(0, esp.mask)
        assertFalse(esp.held)
    }

    @Test fun damagedOrMismatchedRepliesAreNeverAnAcknowledgement() = runTest {
        val corruptEsp = Esp(epoch = 7)
        val corrupt = Harness(corruptEsp).also { it.corruptMaskReply = true }
        corrupt.configure(1, "LF")
        assertEquals("WHEELMASK_REJECTED:INVALID_REPLY", corrupt.result)
        assertNull(corrupt.pending)
        assertTrue(corrupt.statusReads > 0)
        assertEquals(0, corruptEsp.mask, "nothing was written by a bad reply")

        // A reply whose identity does not match the frame is not this command's receipt either.
        val esp = Esp(epoch = 7)
        val wire = Harness(esp)
        val link = object : WheelMaskFlow.Link by wire.link {
            override suspend fun transmit(frame: ByteArray, sequence: Long): ByteArray {
                val text = frame.toString(Charsets.UTF_8)
                wire.sent += text
                if (" WHEELMASK " in text) {
                    return """{"protocol":"ESP-COMM/1.1","boot":1,"session":41,"epoch":7,"seq":${sequence + 1},"at":2,"ok":true,"result":"WHEELMASK"}""".toByteArray()
                }
                return esp.handle(text).toByteArray()
            }
        }
        WheelMaskFlow.configure(1, "LF", link)
        assertEquals("WHEELMASK_REJECTED:INVALID_REPLY", wire.result)
        assertNull(wire.pending)
    }

    @Test fun acknowledgedButUnreportedMaskIsNotConfirmed() = runTest {
        val esp = Esp(epoch = 7).also { it.reportsMask = false }
        val wire = Harness(esp)
        wire.configure(1, "LF")

        assertEquals(WheelMaskFlow.ACKNOWLEDGED, wire.result)
        assertEquals(1, wire.pending, "the pending value survives an unconfirmed readback")
        assertFalse(WheelMaskFlow.confirmed(null, 0))
        assertFalse(WheelMaskFlow.confirmed(1, null), "absent is unknown, not four-wheel mode")
        assertFalse(WheelMaskFlow.confirmed(1, 2))
        assertTrue(WheelMaskFlow.confirmed(1, 1))
    }

    @Test fun aQueuedStopWinsBeforeAnyFrame() = runTest {
        val wire = Harness(Esp(epoch = 7)).also { it.stopQueued = true }
        wire.configure(1, "LF")

        assertEquals(0, wire.sent.size, "a STOP holding the link is never queued behind a config frame")
        assertEquals("WHEELMASK_REJECTED:STOP_QUEUED", wire.result)
        assertEquals(0, wire.statusReads, "no read either: the STOP owns the ATT slot")
    }

    @Test fun aStopThatArrivesAfterHelloAbortsTheRest() = runTest {
        val esp = Esp(epoch = 7)
        val wire = Harness(esp).also { h -> h.afterFrame = { frame -> if (" HELLO" in frame) h.stopQueued = true } }
        wire.configure(1, "LF")

        assertEquals(listOf("HELLO"), wire.verbs, "no WHEELMASK, no RELEASE, no readback behind the STOP")
        assertEquals("WHEELMASK_REJECTED:STOP_QUEUED", wire.result)
        assertEquals(7L, esp.epoch)
        assertEquals(0, esp.mask)
    }

    @Test fun holdActiveIsTheOnlyPreWireConflict() {
        // A live hold is stopped and refused by the caller; owning the session is not a conflict,
        // which is what keeps `releaseHoldMotion()` out of the `motionOwned` path.
        assertEquals(WheelMaskFlow.Entry.HOLD_ACTIVE,
            WheelMaskFlow.entry(allWheelsMasked = false, connected = true, hasSession = true, holdActive = true))
        assertEquals(WheelMaskFlow.Entry.SUBMIT,
            WheelMaskFlow.entry(allWheelsMasked = false, connected = true, hasSession = true, holdActive = false))
        assertEquals(WheelMaskFlow.Entry.ALL_REFUSED,
            WheelMaskFlow.entry(allWheelsMasked = true, connected = true, hasSession = true, holdActive = false))
        assertEquals(WheelMaskFlow.Entry.OFFLINE,
            WheelMaskFlow.entry(allWheelsMasked = false, connected = false, hasSession = true, holdActive = false))
        assertEquals(WheelMaskFlow.Entry.OFFLINE,
            WheelMaskFlow.entry(allWheelsMasked = false, connected = true, hasSession = false, holdActive = false))
        assertEquals("WHEELMASK_REJECTED:HOLD_ACTIVE", WheelMaskFlow.rejection("HOLD_ACTIVE"))
    }
}
