package dev.mibot.runtime.remote

import dev.mibot.host.protocol.AckStatus
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-11 / B5-12: async host commands must not settle after a STOP, and an UNKNOWN finite-goal
 * submission is not a failure (the goal may be live; the console must query, not resubmit).
 */
class RemoteCommandSettlementTest {

    @Test fun anInFlightCommandIsStaleWhenTheStopEpochAdvanced() {
        assertFalse(RemoteAsyncCommandFence.stale(4L, 4L))
        assertTrue(RemoteAsyncCommandFence.stale(4L, 5L))
    }

    @Test fun unknownSubmissionStaysNonTerminalAndCarriesTheTaskId() {
        val submission = EspTaskSubmission(
            state = EspTaskSubmissionState.UNKNOWN,
            taskId = 42,
            boot = 7,
            transport = "WIFI",
            reason = "COMMIT_TIMEOUT",
        )
        assertEquals(AckStatus.ACCEPTED, RemoteFiniteGoalSettlement.status(submission.state))
        val detail = RemoteFiniteGoalSettlement.detail(submission)
        assertTrue("task id must survive settlement", detail.contains("42"))
        assertTrue("console is told to query", detail.contains("查询"))
        assertTrue("console is told not to duplicate", detail.contains("勿重复"))
    }

    @Test fun acceptedAndRejectedKeepTheirTerminalMeaning() {
        assertEquals(AckStatus.ACCEPTED, RemoteFiniteGoalSettlement.status(EspTaskSubmissionState.ACCEPTED))
        assertEquals(AckStatus.REJECTED, RemoteFiniteGoalSettlement.status(EspTaskSubmissionState.REJECTED))
    }
}
