package dev.mibot.core.ble

import kotlin.test.*
import org.junit.Test

class EspBleProtocolTest {
    private val session = EspBleProtocol.Session(7, 9, 1)
    private fun bytes(value: String) = value.toByteArray()
    private fun status(at: Long = 100, boot: Long = 7, sid: Long = 9) = bytes(
        """{"protocol":"ESP-COMM/1.1","boot":$boot,"session":$sid,"epoch":0,"at":$at,"firmware":"fixture","source":0,"armed":false,"fault":false,"network":-1,"bleConnections":1,"pwm":[0,0,0,0],"counts":[1,-2,3,4]}""")
    private fun ack(boot: Long = 7, sid: Long = 9, epoch: Long = 2, seq: Long = 1) = bytes(
        """{"protocol":"ESP-COMM/1.1","boot":$boot,"session":$sid,"epoch":$epoch,"seq":$seq,"ok":true,"result":"STOP"}""")

    @Test fun sessionAndExistingStopEnvelope() {
        assertEquals(session, EspBleProtocol.session(bytes("""{"boot":7,"session":9,"epoch":1,"ok":true,"result":"SESSION"}""")))
        assertEquals("W1 9 2 1 STOP", EspBleProtocol.stop(session, 2, 1).toString(Charsets.UTF_8))
        assertFailsWith<IllegalArgumentException> { EspBleProtocol.stop(session, 0, 1) }
    }
    @Test fun responseMuxCapabilityIsOptionalAndBootFenced() {
        val legacy = """{"boot":7,"session":9,"epoch":1,"ok":true,"result":"SESSION"}"""
        val multiplex = """{"boot":7,"session":9,"epoch":1,"ok":true,"result":"SESSION","navNotify":true}"""
        assertEquals(false, assertNotNull(EspBleProtocol.session(bytes(legacy))).navNotify)
        assertEquals(true, assertNotNull(EspBleProtocol.session(bytes(multiplex))).navNotify)
        assertNull(EspBleProtocol.session(bytes(multiplex.replace("\"navNotify\":true", "\"navNotify\":\"true\""))))
        assertEquals(7L, assertNotNull(EspBleProtocol.session(bytes(multiplex))).boot)
    }
    @Test fun diagnosticReplyKeepsRejectedWireIdentityWithoutAcceptingItAsAck() {
        val reply = """{"protocol":"ESP-COMM/1.1","boot":7,"session":9,"epoch":0,"seq":2,"at":1501,"ok":false,"result":"SESSION"}"""
        assertEquals(EspBleProtocol.CommandReply(7,9,0,2,1501,false,"SESSION"),
            EspBleProtocol.commandReply(bytes(reply)))
        assertFalse(EspBleProtocol.heartbeatAck(bytes(reply),session,1,2))
        assertNull(EspBleProtocol.commandReply(bytes(reply.replace("SESSION", "untrusted input"))))
        assertNull(EspBleProtocol.commandReply(bytes(reply.replace("1501", "-1"))))
        assertNull(EspBleProtocol.commandReply(bytes("AUTH_REQUIRED")))
    }
    @Test fun wifiEnvelopeUsesNestedAckAndRemainsBounded() {
        val raw = """{"protocol":"ESP-COMM/1.1","boot":7,"at":100,"session":9,"epoch":3,"seq":8,"ok":true,"result":"STATUS","ack":{"session":9,"epoch":2,"seq":8,"ok":false,"result":"TARGET_UNAVAILABLE"},"padding":"${"x".repeat(1500)}"}""".toByteArray()
        assertEquals(EspBleProtocol.CommandReply(7, 9, 2, 8, 100, false, "TARGET_UNAVAILABLE"), EspBleProtocol.commandReply(raw))
        assertNull(EspBleProtocol.commandReply(raw + ByteArray(2048)))
        assertNull(EspBleProtocol.commandReply(bytes("""{"protocol":"ESP-COMM/1.1","boot":7,"at":100,"session":9,"epoch":2,"seq":8,"ok":true,"result":"STATUS","ack":null}""")))
    }
    @Test fun stopMustMatchBootSessionEpochSequence() {
        assertTrue(EspBleProtocol.stopAck(ack(), session, 2, 1))
        assertFalse(EspBleProtocol.stopAck(ack(boot = 8), session, 2, 1))
        assertFalse(EspBleProtocol.stopAck(ack(sid = 10), session, 2, 1))
        // Firmware returns its monotonic epoch; a concurrent Wi-Fi STOP may advance epoch above BLE's sent epoch.
        assertTrue(EspBleProtocol.stopAck(ack(epoch = 3), session, 2, 1))
        assertFalse(EspBleProtocol.stopAck(ack(epoch = 1), session, 2, 1))
        assertFalse(EspBleProtocol.stopAck(ack(seq = 2), session, 2, 1))
        assertFalse(EspBleProtocol.stopAck(bytes(ack().toString(Charsets.UTF_8).replace("true", "false")), session, 2, 1))
    }
    @Test fun helloAndHeartbeatRequireTheirOwnCorrelatedReply() {
        assertEquals("W1 9 1 1 HELLO",EspBleProtocol.hello(session,1,1).toString(Charsets.UTF_8))
        assertEquals("W1 9 1 2 HEARTBEAT",EspBleProtocol.heartbeat(session,1,2).toString(Charsets.UTF_8))
        fun response(result:String,seq:Long=1)=bytes(ack(epoch=1,seq=seq).toString(Charsets.UTF_8).replace("STOP",result))
        assertTrue(EspBleProtocol.helloAck(response("HELLO"),session,1,1))
        assertFalse(EspBleProtocol.helloAck(response("STOP"),session,1,1))
        assertFalse(EspBleProtocol.helloAck(response("HELLO",2),session,1,1))
        assertFalse(EspBleProtocol.helloAck(response("HELLO"),session.copy(boot=8),1,1))
        assertTrue(EspBleProtocol.heartbeatAck(response("HEARTBEAT",2),session,1,2))
        assertFalse(EspBleProtocol.heartbeatAck(response("HELLO",2),session,1,2))
        assertFalse(EspBleProtocol.heartbeatAck(response("HEARTBEAT",1),session,1,2))
        assertFailsWith<IllegalArgumentException>{EspBleProtocol.heartbeat(session,1,0)}
    }
    @Test fun protectedStatusAndFreshnessAreIndependentOfBond() {
        val value = assertNotNull(EspBleProtocol.status(status()))
        assertTrue(EspBleProtocol.matches(value, session))
        assertFalse(EspBleProtocol.matches(assertNotNull(EspBleProtocol.status(status(boot = 8))), session))
        assertFalse(EspBleProtocol.matches(assertNotNull(EspBleProtocol.status(status(sid = 10))), session))
        assertNull(EspBleProtocol.status(bytes("AUTH_REQUIRED")))
        assertNull(EspBleProtocol.status(bytes(status().toString(Charsets.UTF_8).replace("false", "\"false\""))))
        assertNull(EspBleProtocol.status(bytes(status().toString(Charsets.UTF_8).replace("[0,0,0,0]", "[0,0,0]"))))
        assertTrue(EspBleProtocol.fresh(100, 2100))
        assertFalse(EspBleProtocol.fresh(100, 2101))
        assertFalse(EspBleProtocol.fresh(100, 99))
        assertFalse(EspBleProtocol.fresh(0, 100))
    }
    @Test fun duplicateAndOlderStatusCannotRefreshButUint32WrapCan() {
        val previous = assertNotNull(EspBleProtocol.status(status()))
        assertEquals(1000, EspBleProtocol.observationTime(previous, 1000, previous, 1500))
        assertEquals(1000, EspBleProtocol.observationTime(previous, 1000, assertNotNull(EspBleProtocol.status(status(at = 99))), 1500))
        assertEquals(1500, EspBleProtocol.observationTime(previous, 1000, assertNotNull(EspBleProtocol.status(status(at = 101))), 1500))
        assertEquals(1500, EspBleProtocol.observationTime(assertNotNull(EspBleProtocol.status(status(at = 0xffffffffL))), 1000,
            assertNotNull(EspBleProtocol.status(status(at = 10))), 1500))
    }
    @Test fun provisioningReusesFirmwareFormatAndValidatesUtf8ByteLimits() {
        assertEquals("PHONE\nfixture\n12345678", assertNotNull(EspBleProtocol.provision("PHONE", "fixture", "12345678")).toString(Charsets.UTF_8))
        assertNull(EspBleProtocol.provision("OTHER", "fixture", "12345678"))
        assertNull(EspBleProtocol.provision("PC", "a\nb", "12345678"))
        assertNull(EspBleProtocol.provision("AP", "fixture", "1234567"))
        assertNull(EspBleProtocol.provision("PC", "测".repeat(11), "12345678"))
        assertNull(EspBleProtocol.provision("PC", "fixture", "x".repeat(64)))
        assertFalse(EspBleProtocol.provisionQueued(bytes("""{"ok":false,"result":"PROVISION_QUEUED"}""")))
        assertTrue(EspBleProtocol.provisionQueued(bytes("""{"ok":true,"result":"PROVISION_QUEUED"}""")))
    }
    @Test fun malformedNumericAndOversizedRepliesAreRejected() {
        assertNull(EspBleProtocol.status(bytes(status().toString(Charsets.UTF_8).replace("\"boot\":7", "\"boot\":7.0"))))
        assertNull(EspBleProtocol.status(bytes(status().toString(Charsets.UTF_8).replace("[0,0,0,0]", "[18446744073709551616,0,0,0]"))))
        assertNull(EspBleProtocol.session(bytes("x".repeat(513))))
        assertNull(EspBleProtocol.session(bytes("""{"boot":7,"session":0,"epoch":1,"ok":true,"result":"SESSION"}""")))
    }

    @Test fun motionAckUsesJsonAndAllWireIdentityFields() {
        val frame = """{"protocol":"ESP-COMM/1.1","boot":7,"session":9,"epoch":2,"seq":8,"at":123,"ok":true,"result":"TAKEOVER"}"""
        assertTrue(EspBleProtocol.ack(bytes(frame), session, 2, 8, "TAKEOVER"))
        for ((from,to) in listOf("\"boot\":7" to "\"boot\":8", "\"session\":9" to "\"session\":10",
            "\"epoch\":2" to "\"epoch\":1", "\"seq\":8" to "\"seq\":7", "TAKEOVER" to "HEARTBEAT",
            "true" to "false")) assertFalse(EspBleProtocol.ack(bytes(frame.replace(from,to)), session, 2, 8, "TAKEOVER"))
        assertFalse(EspBleProtocol.ack(bytes("W1 9 2 8 OK TAKEOVER"),session,2,8,"TAKEOVER"))
    }
    @Test fun ownerSessionStopCounterAndEnabledAreIndependentOfPeerSession() {
        val frame = status().toString(Charsets.UTF_8).dropLast(1) + ",\"ownerSession\":42,\"stopCounter\":5,\"enabled\":false}"
        val parsed = assertNotNull(EspBleProtocol.status(bytes(frame)))
        assertEquals(9L, parsed.session); assertEquals(42L, parsed.ownerSession)
        assertEquals(5L,parsed.stopCounter);assertEquals(false,parsed.enabled)
        assertNull(EspBleProtocol.status(bytes(frame.replace("\"stopCounter\":5","\"stopCounter\":-1"))))
    }
    @Test fun degradedWheelFieldsAreOptionalAndOldFramesStayUnknown() {
        // The pre-F2 BLE frame has none of these fields; it must keep parsing and must say unknown
        // rather than invent four-wheel mode.
        val legacy = assertNotNull(EspBleProtocol.status(status()))
        assertNull(legacy.wheelMask)
        assertNull(legacy.degraded)
        assertNull(legacy.autoSuspect)

        val extended = status().toString(Charsets.UTF_8).dropLast(1) +
            ",\"manualPwmCeiling\":120,\"degraded\":true,\"wheelMask\":4,\"autoSuspect\":8}"
        val parsed = assertNotNull(EspBleProtocol.status(bytes(extended)))
        assertEquals(4, parsed.wheelMask)
        assertEquals(true, parsed.degraded)
        assertEquals(8, parsed.autoSuspect)
        assertEquals(120, parsed.manualPwmCeiling)
        // Bounded/typed just like every other optional number: a bad mask or a string boolean is
        // an invalid frame, not a silently half-parsed one.
        assertNull(EspBleProtocol.status(bytes(extended.replace("\"wheelMask\":4", "\"wheelMask\":16"))))
        assertNull(EspBleProtocol.status(bytes(extended.replace("\"degraded\":true", "\"degraded\":\"true\""))))
    }
}
