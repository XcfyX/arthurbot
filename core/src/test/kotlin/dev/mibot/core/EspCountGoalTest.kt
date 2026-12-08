package dev.mibot.core

import dev.mibot.core.link.EspLinkProtocol as W1
import dev.mibot.core.link.EspCountGoalFeedback
import kotlin.test.*

class EspCountGoalTest {
    private val target = listOf(100, 200, -100, -200)
    private fun json(state: String = "COMPLETED", reason: String = "ENCODER_SETTLED", progress: String = "100,200,-100,-200") =
        """{"protocol":"ESP-COMM/1.1","boot":71,"at":500,"session":7,"epoch":2,"seq":9,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":7,"epoch":1,"seq":3,"state":"$state","reason":"$reason","delta":[100,200,-100,-200],"progress":[$progress]}}"""
    private fun parse(text: String) = EspCountGoalFeedback.parse(text.toByteArray())

    @Test fun fourWheelFrameAndRenewalMatchFirmwareTokens() {
        assertEquals("W1 7 1 3 MOVECOUNTS 100 200 -100 -200 400 200 1000",
            (W1.moveCounts(7, 1, 3, target, 400, 200, 1000) as W1.Build.Ok).text)
        assertEquals("W1 7 1 4 RENEWCOUNTS 3 200 1100", (W1.renewCounts(7, 1, 4, 3, 200, 1100) as W1.Build.Ok).text)
        assertEquals("W1 7 1 5 GOALSTATUS", (W1.goalStatus(7, 1, 5) as W1.Build.Ok).text)
    }
    @Test fun invalidGoalsAreRejectedBeforeWire() {
        for (delta in listOf(emptyList(), listOf(0, 0, 0, 0), listOf(7, 0, 0, 0), listOf(Int.MIN_VALUE, 0, 0, 0), listOf(20001, 0, 0, 0)))
            assertTrue(W1.moveCounts(7, 1, 3, delta, 400, 200, 1000) is W1.Build.Refused)
        assertTrue(W1.moveCounts(7, 1, 3, target, 2001, 200, 1000) is W1.Build.Refused)
        assertTrue(W1.moveCounts(7, 1, 3, target, 24, 200, 1000) is W1.Build.Refused)
    }
    @Test fun renewalRequiresFreshBoundedLeaseAndOrigin() {
        assertTrue(W1.renewCounts(7, 1, 4, 0, 200, 1000) is W1.Build.Refused)
        assertTrue(W1.renewCounts(7, 1, 4, 3, 251, 1000) is W1.Build.Refused)
        assertTrue(W1.renewCounts(7, 1, 4, 3, 200, 0x100000000) is W1.Build.Refused)
        assertTrue(W1.moveCounts(7, 0, 3, target, 400, 200, 1000) is W1.Build.Refused)
        assertTrue(W1.moveCounts(7, 1, Int.MAX_VALUE.toLong() + 1, target, 400, 200, 1000) is W1.Build.Refused)
    }
    @Test fun longestFrameFitsFirmwareAndNegotiatedBleMtu() {
        val command = (W1.moveCounts(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong(),
            List(4) { -20000 }, 2000, 250, 0xffffffff) as W1.Build.Ok).text
        assertTrue(command.length <= 128)
        assertTrue(W1.fitsMtu(command, 247))
        assertTrue(W1.Op.MOVECOUNTS.motion && W1.Op.RENEWCOUNTS.motion && !W1.Op.GOALSTATUS.motion)
    }
    @Test fun completionMustMatchBootOriginalEpochSeqAndExactTargets() {
        val feedback = assertNotNull(parse(json()))
        assertTrue(feedback.completedFor(71, 7, 1, 3, target))
        assertFalse(feedback.completedFor(72, 7, 1, 3, target))
        assertFalse(feedback.completedFor(71, 8, 1, 3, target))
        assertFalse(feedback.completedFor(71, 7, 2, 3, target))
        assertFalse(feedback.completedFor(71, 7, 1, 4, target))
        assertFalse(feedback.completedFor(71, 7, 1, 3, List(4) { 100 }))
        assertFalse(feedback.available) // Software support cannot grant hardware enablement.
    }
    @Test fun acceptanceSettlingCancelledAndFaultNeverComplete() {
        for (state in listOf("RUNNING", "SETTLING", "CANCELLED", "FAULT"))
            assertFalse(assertNotNull(parse(json(state))).completedFor(71, 7, 1, 3, target))
        assertNull(parse(json().replace("GOALSTATUS", "MOVECOUNTS")))
    }
    @Test fun outsideToleranceAndWrongCompletionReasonFailClosed() {
        assertFalse(assertNotNull(parse(json(progress="105,200,-100,-200"))).completedFor(71, 7, 1, 3, target))
        assertFalse(assertNotNull(parse(json(reason="ACCEPTED"))).completedFor(71, 7, 1, 3, target))
    }
    @Test fun malformedFeedbackCannotBeDefaultedToSuccess() {
        assertNull(parse(json().replace("100,200,-100,-200", "100,200")))
        assertNull(parse(json().replace("\"boot\":71", "\"boot\":\"71\"")))
        assertNull(parse(json().replace("\"boot\":71", "\"boot\":18446744073709551687")))
        assertNull(parse(json().replace("\"available\":false", "\"available\":0")))
        assertNull(parse(json().replace("\"session\":7", "\"session\":0")))
        assertNull(parse(json().replace("\"state\":\"COMPLETED\"", "\"state\":\"UNKNOWN\"")))
    }
}
