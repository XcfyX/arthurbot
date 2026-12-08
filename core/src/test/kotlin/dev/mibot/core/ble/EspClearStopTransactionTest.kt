package dev.mibot.core.ble

import kotlin.test.*
import org.junit.Test

/**
 * Batch-2 CLEARSTOP rules (Gemini 2026-12-01). These pin the parts the two App transports both rely
 * on: the STATUS read path, the meaning of the firmware's answer, and when one rebuild is allowed.
 */
class EspClearStopTransactionTest {
    private fun bytes(value: String) = value.toByteArray()
    private fun status(extra: String = "") = bytes(
        """{"protocol":"ESP-COMM/1.1","boot":7,"session":9,"epoch":2,"at":100,"firmware":"fixture",""" +
            """"source":1,"armed":false,"fault":false,"network":-1,"bleConnections":1,""" +
            """"pwm":[0,0,0,0],"counts":[0,0,0,0]${if (extra.isEmpty()) "" else ",$extra"}}""")

    @Test fun statusReadPathCarriesLatchAttributionAndOwner() {
        val parsed = assertNotNull(EspBleProtocol.status(status(
            """"owner":"WIFI","estop":{"latched":true,"reason":"ESTOP","seq":42,"source":"WIFI","atMs":12345}""")))
        assertEquals("WIFI", parsed.owner)
        assertEquals(true, parsed.estopLatched)
        assertEquals("ESTOP", parsed.estopReason)
        assertEquals(42L, parsed.estopSeq)
        assertEquals("WIFI", parsed.estopSource)
        assertEquals(12345L, parsed.estopAtMs)

        // Old BLE firmware: no estop object, only the flat flag, and everything else stays unknown.
        val flat = assertNotNull(EspBleProtocol.status(status("\"estopLatched\":true")))
        assertNull(flat.owner)
        assertEquals(true, flat.estopLatched)
        assertNull(flat.estopReason)
        assertNull(flat.estopSeq)
        val legacy = assertNotNull(EspBleProtocol.status(status()))
        assertNull(legacy.estopLatched)
        assertNull(legacy.estopSeq)
        assertNull(legacy.estopSource)

        // Typed like the rest of STATUS: a malformed attribution invalidates the frame.
        assertNull(EspBleProtocol.status(status(
            """"estop":{"latched":true,"seq":-1}""")))
        assertNull(EspBleProtocol.status(status(""""estopLatched":"true"""")))
    }

    @Test fun noLatchIsClearedEvenWhenTheFirmwareAnswersNotOk() {
        // Batch-1 firmware answers a release of an already-clear latch with ok=false,result=NO_LATCH.
        assertEquals(EspClearStopPolicy.Verdict.CLEARED, EspClearStopPolicy.classify("NO_LATCH", false))
        assertEquals(EspClearStopPolicy.Verdict.CLEARED, EspClearStopPolicy.classify("STOPCLEARED", true))
        assertEquals(EspClearStopPolicy.Verdict.INVALID_REPLY, EspClearStopPolicy.classify("STOPCLEARED", false))
        assertTrue(EspClearStopPolicy.isCleared(EspClearStopPolicy.classify("NO_LATCH", false)))
    }

    @Test fun sessionClassGetsExactlyOneRebuild() {
        for (result in listOf("SESSION", "RETIRED_SESSION", "STALE")) {
            val verdict = EspClearStopPolicy.classify(result, false)
            assertEquals(EspClearStopPolicy.Verdict.SESSION_CLASS, verdict)
            assertTrue(EspClearStopPolicy.mayRebuild(verdict, 0))
            assertFalse(EspClearStopPolicy.mayRebuild(verdict, 1), "$result must be final after one rebuild")
        }
        assertFalse(EspClearStopPolicy.mayRebuild(EspClearStopPolicy.Verdict.DETERMINISTIC_REFUSAL, 0))
        assertFalse(EspClearStopPolicy.mayRebuild(EspClearStopPolicy.Verdict.OWNER_BLOCKED, 0))
        assertEquals(1, EspClearStopPolicy.MAX_SESSION_REBUILDS)
    }

    @Test fun deterministicRefusalsAreNeverRetried() {
        for (result in listOf("NOT_STATIONARY", "NVS_FAIL", "LATCH_MISMATCH")) {
            val verdict = EspClearStopPolicy.classify(result, false)
            assertEquals(EspClearStopPolicy.Verdict.DETERMINISTIC_REFUSAL, verdict)
            assertTrue(EspClearStopPolicy.isDeterministic(verdict))
            assertFalse(EspClearStopPolicy.mayRebuild(verdict, 0))
            assertFalse(EspClearStopPolicy.isCleared(verdict))
        }
        assertEquals(EspClearStopPolicy.Verdict.OWNER_BLOCKED, EspClearStopPolicy.classify("OWNER_BUSY", false))
        assertTrue(EspClearStopPolicy.isDeterministic(EspClearStopPolicy.Verdict.OWNER_BLOCKED))
    }

    @Test fun externalClearAndNewLatchConvergeWithoutRetry() {
        val external = EspClearStopPolicy.classify("CLEARED_EXTERNALLY", false)
        assertTrue(EspClearStopPolicy.isCleared(external))
        assertFalse(EspClearStopPolicy.mayRebuild(external, 0))
        val newer = EspClearStopPolicy.classify("CANCELLED_NEW_LATCH", false)
        assertEquals(EspClearStopPolicy.Verdict.CANCELLED_NEW_LATCH, newer)
        assertFalse(EspClearStopPolicy.isCleared(newer))
        assertFalse(EspClearStopPolicy.mayRebuild(newer, 0))
    }

    @Test fun sessionVerdictUsesTheBoardsOwnerSessionNotTheLocalNumber() {
        fun check(
            localSession: Long = 9L, localBoot: Long = 7L, statusBoot: Long = 7L,
            ownerSession: Long = 0L, owner: String = "NONE",
            lastStatusAtMs: Long = 1_000L, nowMs: Long = 1_100L, heartbeatAtMs: Long = 1_000L,
        ) = EspClearStopPolicy.sessionVerdict(localSession, localBoot, statusBoot,
            ownerSession, owner, lastStatusAtMs, nowMs, heartbeatAtMs)

        // A non-zero local session is not proof: the board's session_ can be empty (HELLO claims it).
        assertEquals(EspClearStopPolicy.SessionVerdict.READY, check(ownerSession = 0L))
        // A foreign owner session means the local nonce is stale, even though it looks non-zero.
        assertEquals(EspClearStopPolicy.SessionVerdict.RENEW, check(ownerSession = 42L))
        assertEquals(EspClearStopPolicy.SessionVerdict.RENEW, check(localSession = 0L, ownerSession = 42L))
        // Deliberately no steal: another transport is the owner.
        assertEquals(EspClearStopPolicy.SessionVerdict.EXTERNAL_SERIAL, check(owner = "SERIAL"))
        assertEquals(EspClearStopPolicy.SessionVerdict.EXTERNAL_BLE, check(owner = "BLE"))
        assertEquals(EspClearStopPolicy.SessionVerdict.BOOT_CHANGED, check(statusBoot = 8L))
        // Silent heartbeat beyond 800 ms or a stale status stream rebuilds the session.
        assertEquals(EspClearStopPolicy.SessionVerdict.RENEW, check(heartbeatAtMs = 0L))
        assertEquals(EspClearStopPolicy.SessionVerdict.RENEW, check(heartbeatAtMs = 900L, nowMs = 1_900L))
        assertEquals(EspClearStopPolicy.SessionVerdict.RENEW, check(lastStatusAtMs = 500L, nowMs = 2_100L))
        assertEquals(EspClearStopPolicy.SessionVerdict.READY, check())
    }

    @Test fun failedExchangeReadbackDistinguishesExternalClearFromNewLatch() {
        assertEquals(EspClearStopPolicy.Verdict.CLEARED_EXTERNALLY,
            EspClearStopPolicy.readbackVerdict(latched = false, seq = 42L, initialSeq = 42L))
        assertEquals(EspClearStopPolicy.Verdict.CANCELLED_NEW_LATCH,
            EspClearStopPolicy.readbackVerdict(latched = true, seq = 43L, initialSeq = 42L))
        assertNull(EspClearStopPolicy.readbackVerdict(latched = true, seq = 42L, initialSeq = 42L))
        assertNull(EspClearStopPolicy.readbackVerdict(latched = null, seq = null, initialSeq = 42L))
        // One tap is one bounded transaction, not a background retry loop.
        assertEquals(5_000L, EspClearStopPolicy.TOTAL_BUDGET_MS)
        assertEquals(1_000L, EspClearStopPolicy.STATUS_READ_TIMEOUT_MS)
        assertEquals(1_200L, EspClearStopPolicy.STEP_ACK_TIMEOUT_MS)
    }
}
