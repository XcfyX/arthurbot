package dev.mibot.core.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4b-01 残余 / B1b-08: the manual take-over path used a cached transport snapshot as proof that
 * the robot was stopped. A default `NOT_SENT` value or an acknowledgement captured before a
 * reconnect therefore read as "standstill". These checks pin the generation and receipt rules.
 */
class SafetyStopProofTest {
    private fun proven() = SessionStopEvidence(
        linkGeneration = 2,
        stopGeneration = 2,
        ackGeneration = 2,
        stopAck = "ESP_ACK_STOP",
        latched = false,
        stopCounter = 9,
        fresh = true,
    )

    @Test
    fun aStopAcknowledgedInTheCurrentSessionProvesStandstill() {
        assertEquals(StopProof.Proven, SafetyStopProof.prove(proven()))
        assertEquals(StopProof.Proven, SafetyStopProof.prove(proven().copy(stopAck = "HTTP_ACK_STOP")))
        assertEquals(StopProof.Proven, SafetyStopProof.prove(proven().copy(stopAck = "ACK_ACCEPTED")))
        // An ESTOP whose latch was explicitly cleared is proof too; it cannot be taken with the
        // latch still up, which the ESTOP_LATCHED case below pins.
        assertEquals(StopProof.Proven, SafetyStopProof.prove(proven().copy(stopAck = "ESP_ACK_ESTOP")))
    }

    @Test
    fun aFreshButNeverStoppedSnapshotIsNotProof() {
        // The old gate accepted `NOT_SENT` as ready, so a freshly reconnected link with a goal still
        // running from the previous session authorized the gesture without any STOP evidence.
        val neverSent = proven().copy(stopAck = "NOT_SENT", stopGeneration = 0, ackGeneration = 0)
        assertEquals(StopProof.Unproven("NO_STOP_IN_SESSION"), SafetyStopProof.prove(neverSent))
        assertEquals(StopProof.Unproven("STOP_UNCONFIRMED"),
            SafetyStopProof.prove(proven().copy(stopAck = "SENT_NOT_ACKNOWLEDGED")))
        assertEquals(StopProof.Unproven("STOP_UNCONFIRMED"),
            SafetyStopProof.prove(proven().copy(stopAck = "STOP_REJECTED")))
    }

    @Test
    fun anAcknowledgementFromBeforeTheReconnectIsNotAppliedToTheNewSession() {
        // "prepare 异步停机返回旧快照": the STOP was requested and acknowledged in generation 1, the
        // link then dropped, and the reconnect is generation 2. Reusing the old ACK must be refused.
        val staleAck = proven().copy(linkGeneration = 2, stopGeneration = 1, ackGeneration = 1)
        assertEquals(StopProof.Unproven("STOP_FROM_OTHER_SESSION"), SafetyStopProof.prove(staleAck))
        assertEquals(StopProof.Unproven("ACK_FROM_OTHER_SESSION"),
            SafetyStopProof.prove(proven().copy(stopGeneration = 2, ackGeneration = 1)))
    }

    @Test
    fun anUnacknowledgedStopIsNotBlamedOnAnotherSession() {
        // Q71 (#549): the writer clears ackGeneration to 0 whenever a STOP went out and the reply
        // was not accepted. That is "no ACK captured", not "an ACK from a different session"; the
        // old ordering made Round 14 chase a generation mismatch that never happened.
        assertEquals(
            StopProof.Unproven("STOP_UNCONFIRMED"),
            SafetyStopProof.prove(proven().copy(stopGeneration = 2, ackGeneration = 0, stopAck = "SENT_UNCONFIRMED")),
        )
        // A live mismatch is still reported as such, so the distinction survives the fix.
        assertEquals(
            StopProof.Unproven("ACK_FROM_OTHER_SESSION"),
            SafetyStopProof.prove(proven().copy(stopGeneration = 2, ackGeneration = 1)),
        )
    }

    @Test
    fun staleAndUnknownLatchStatesAreRefused() {
        assertEquals(StopProof.Unproven("STALE_SNAPSHOT"), SafetyStopProof.prove(proven().copy(fresh = false)))
        assertEquals(StopProof.Unproven("ESTOP_LATCHED"), SafetyStopProof.prove(proven().copy(latched = true)))
        // Unknown is not false: older firmware that omits the latch may not authorize a gesture.
        assertEquals(StopProof.Unproven("LATCH_UNKNOWN"), SafetyStopProof.prove(proven().copy(latched = null)))
        assertEquals(StopProof.Unproven("NO_LINK_SESSION"), SafetyStopProof.prove(proven().copy(linkGeneration = 0)))
    }
}

/** Latch release must check the latch it is about to clear, not the one the UI last painted. */
class LatchClearRulesTest {
    @Test
    fun matchingLatchMayBeReleased() {
        assertEquals(LatchClearVerdict.Allowed, LatchClearRules.check(connected = true, observedLatched = true, expectedLatched = true))
        assertEquals(LatchClearVerdict.Allowed, LatchClearRules.check(connected = true, observedLatched = false, expectedLatched = false))
    }

    @Test
    fun mismatchIsRefusedAndNamed() {
        // The board already cleared the latch (or never set it): CLEARSTOP would answer NO_LATCH
        // while the caller believed it released an active stop.
        assertEquals(LatchClearVerdict.Refused("${LatchClearRules.STATE_MISMATCH}:expected=true observed=false"),
            LatchClearRules.check(connected = true, observedLatched = false, expectedLatched = true))
        assertEquals(LatchClearVerdict.Refused("${LatchClearRules.STATE_MISMATCH}:expected=false observed=true"),
            LatchClearRules.check(connected = true, observedLatched = true, expectedLatched = false))
    }

    @Test
    fun unknownOrOfflineIsRefused() {
        assertEquals(LatchClearVerdict.Refused(LatchClearRules.STATE_UNKNOWN),
            LatchClearRules.check(connected = true, observedLatched = null, expectedLatched = true))
        assertEquals(LatchClearVerdict.Refused(LatchClearRules.LINK_UNAVAILABLE),
            LatchClearRules.check(connected = false, observedLatched = true, expectedLatched = true))
    }
}

/**
 * B4b-11: queued chunks and an owed STOP across a link loss. The fence is the pure half of the
 * App-side generation rule that the transports use; the firmware already fences goals by stop
 * counter, so no second firmware generation is introduced.
 */
class LinkSessionFenceTest {
    @Test
    fun chunksQueuedUnderARetiredSessionMayNotContinue() {
        val fence = LinkSessionFence()
        val first = fence.open()
        assertTrue(fence.mayRun(first))
        fence.lost(hadActiveWork = false)
        val second = fence.open()
        assertEquals(first + 1, second)
        assertFalse("a chunk tagged with the old session may not run", fence.mayRun(first))
        assertTrue(fence.mayRun(second))
    }

    @Test
    fun aLostSessionWithLiveWorkOwesAStopThatSurvivesReconnect() {
        val fence = LinkSessionFence()
        val first = fence.open()
        assertTrue(fence.requestStop(first))
        fence.lost(hadActiveWork = true)
        assertTrue(fence.owesStop())
        val second = fence.open()
        assertFalse("nothing may run before the owed STOP is confirmed", fence.mayRun(second))
        // A confirmation from the dead session is ignored: only the replay in the new one counts.
        assertFalse(fence.confirmStop(first))
        assertTrue(fence.owesStop())
        assertTrue(fence.requestStop(second))
        assertTrue(fence.confirmStop(second))
        assertFalse(fence.owesStop())
        assertTrue(fence.mayRun(second))
        assertFalse(fence.mayRun(first))
    }

    @Test
    fun aStopRequestedWhileOfflineIsReplayedOnTheNextSession() {
        val fence = LinkSessionFence()
        val first = fence.open()
        fence.lost(hadActiveWork = false)
        assertFalse(fence.owesStop())
        // The operator pressed STOP while there was no link: that request must not vanish.
        assertTrue(fence.requestStop(first))
        assertTrue(fence.owesStop())
        val second = fence.open()
        assertFalse(fence.mayRun(second))
        assertTrue(fence.requestStop(second))
        assertTrue(fence.confirmStop(second))
        assertTrue(fence.mayRun(second))
    }

    @Test
    fun onlyTheCurrentGenerationCanConfirmAStop() {
        val fence = LinkSessionFence()
        val first = fence.open()
        fence.requestStop(first)
        fence.lost(hadActiveWork = true)
        val second = fence.open()
        assertTrue(fence.requestStop(second))
        assertTrue(fence.confirmStop())
        assertTrue(fence.mayRun(second))
        // A reply that arrives after the session changed again must be ignored, not clear a STOP
        // that belongs to the newer generation.
        fence.lost(hadActiveWork = true)
        val third = fence.open()
        assertTrue(fence.owesStop())
        assertFalse(fence.confirmStop(second))
        assertFalse(fence.mayRun(third))
    }
}
