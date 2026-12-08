package dev.mibot.core.ble

import kotlinx.coroutines.test.runTest
import kotlin.test.*
import org.junit.Test

class RetiredSessionRecoveryTest {
    private class Wire(var session: Long, private val replies: List<String>) {
        val sent = mutableListOf<Long>()
        val verbs = mutableListOf<String>()
        var renewals = 0
        fun send(verb: String): RetiredSessionRecovery.Attempt<String> {
            val reply = replies[sent.size]
            sent += session; verbs += verb
            return RetiredSessionRecovery.Attempt(reply, reply == "RETIRED_SESSION")
        }
        fun renew() { renewals++; session += 1 }
    }

    /**
     * The device sequence: a STOP retired the session, the operator pressed again. The ESP answers
     * the stale TAKEOVER with RETIRED_SESSION and hands out a new nonce; the press must still reach
     * the controller, so the request is replayed with that new nonce instead of being dropped.
     */
    @Test fun pressAfterStopReplaysTakeoverWithRenewedSession() = runTest {
        val wire = Wire(session = 1622269238L, replies = listOf("RETIRED_SESSION", "TAKEOVER"))
        var stopQueued = false
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = {
                stopQueued = false
                wire.renew()
            },
            stopQueued = { stopQueued },
            connected = { true },
        )
        assertEquals("TAKEOVER", final, "the press must end in an accepted hand-over, not a refusal")
        assertEquals(listOf(1622269238L, 1622269239L), wire.sent,
            "exactly two frames: the stale request and the replay on the renewed session")
        assertEquals(1, wire.renewals)
        assertNotEquals(wire.sent[0], wire.sent[1], "the replay must not reuse the retired nonce")
    }

    /** A STOP that lands while the nonce is being renewed outranks the replay. */
    @Test fun stopQueuedDuringRenewalCancelsTheReplay() = runTest {
        val wire = Wire(session = 10L, replies = listOf("RETIRED_SESSION"))
        var stopped = false
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = { wire.renew(); stopped = true },
            stopQueued = { stopped },
            connected = { true },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(1, wire.renewals)
        assertEquals(1, wire.sent.size, "a queued STOP must not be followed by another takeover frame")
    }

    /** B5e-10: a STOP already waiting before renewal is never delayed by an ATT renewal. */
    @Test fun stopQueuedBeforeRenewalSkipsTheRenewalEntirely() = runTest {
        val wire = Wire(session = 10L, replies = listOf("RETIRED_SESSION"))
        var stopped = true
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = { wire.renew(); stopped = false },
            stopQueued = { stopped },
            connected = { true },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(0, wire.renewals, "a queued STOP must be served before any nonce renewal")
        assertEquals(1, wire.sent.size)
    }

    /** B5e-10: an e-stop latch is checked before any renewal is attempted. */
    @Test fun latchedEstopBeforeRenewalSkipsTheRenewal() = runTest {
        val wire = Wire(session = 10L, replies = listOf("RETIRED_SESSION"))
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = wire::renew,
            stopQueued = { false },
            connected = { true },
            stopLatched = { true },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(0, wire.renewals, "a latched e-stop must win before any nonce renewal")
        assertEquals(1, wire.sent.size)
    }

    /** A dropped GATT already invalidated the renewed nonce; nothing may be replayed on it. */
    @Test fun disconnectDuringRenewalCancelsTheReplay() = runTest {
        val wire = Wire(session = 10L, replies = listOf("RETIRED_SESSION"))
        var linked = true
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = { wire.renew(); linked = false },
            stopQueued = { false },
            connected = { linked },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(1, wire.renewals)
        assertEquals(1, wire.sent.size)
    }

    /** B5e-10: a GATT that is already gone is not renewed at all. */
    @Test fun disconnectedBeforeRenewalSkipsTheRenewal() = runTest {
        val wire = Wire(session = 10L, replies = listOf("RETIRED_SESSION"))
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = wire::renew,
            stopQueued = { false },
            connected = { false },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(0, wire.renewals)
        assertEquals(1, wire.sent.size)
    }

    /** A controller that retires the renewed nonce too gets one reply, not an unbounded loop. */
    @Test fun replayHappensOnlyOnce() = runTest {
        val wire = Wire(session = 20L, replies = listOf("RETIRED_SESSION", "RETIRED_SESSION", "TAKEOVER"))
        val final = RetiredSessionRecovery.run(
            verb = "TAKEOVER",
            send = { wire.send("TAKEOVER") },
            renew = wire::renew,
            stopQueued = { false },
            connected = { true },
        )
        assertEquals("RETIRED_SESSION", final)
        assertEquals(2, wire.sent.size)
        assertEquals(2, wire.renewals, "the nonce is still renewed for the next attempt")
    }

    /** HELLO/CLEARSTOP share the retired-nonce rule; DRIVE/STOP have no nonce of their own and are never replayed. */
    @Test fun onlyNonceBearingVerbsAreReplayed() = runTest {
        assertTrue(RetiredSessionRecovery.resendAfterRenewal("HELLO", stopQueued = false, connected = true))
        assertTrue(RetiredSessionRecovery.resendAfterRenewal("TAKEOVER", stopQueued = false, connected = true))
        assertTrue(RetiredSessionRecovery.resendAfterRenewal("CLEARSTOP", stopQueued = false, connected = true))
        assertFalse(RetiredSessionRecovery.resendAfterRenewal("DRIVE", stopQueued = false, connected = true))
        assertFalse(RetiredSessionRecovery.resendAfterRenewal("ARM", stopQueued = false, connected = true))
        assertFalse(RetiredSessionRecovery.resendAfterRenewal("STOP", stopQueued = false, connected = true))
        assertFalse(RetiredSessionRecovery.resendAfterRenewal("RELEASE", stopQueued = false, connected = true))
    }
}
