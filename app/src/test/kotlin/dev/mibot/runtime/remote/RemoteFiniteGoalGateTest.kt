package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6a-04: the submit button used `armed` as if it were the STOP latch, so a latched or faulty
 * ESP (which reports `armed=false`) left the button enabled and a remote console could submit a
 * finite goal into a latched robot. The gate now refuses on the actual latch/fault and on a
 * submission that has not settled yet.
 */
class RemoteFiniteGoalGateTest {
    private fun ready() = RemoteFiniteGoalGate.Inputs(
        activeLink = "LAN",
        telemetryFresh = true,
        goalActive = false,
        stopLatched = false,
        fault = false,
        armed = false,
        parametersValid = true,
        inFlight = false,
    )

    @Test fun idleLinkedRobotAllowsSubmission() {
        assertNull(RemoteFiniteGoalGate.refusal(ready()))
        assertTrue(RemoteFiniteGoalGate.enabled(ready()))
    }

    @Test fun stopLatchRefusesSubmissionEvenWhenTheEspIsDisarmed() {
        // The old gate only looked at `armed`, and a latched ESP reports armed=false.
        assertEquals("ESP 急停锁存中，先解除再提交",
            RemoteFiniteGoalGate.refusal(ready().copy(stopLatched = true, armed = false)))
    }

    @Test fun espFaultRefusesSubmission() {
        assertEquals("ESP 故障中",
            RemoteFiniteGoalGate.refusal(ready().copy(fault = true, armed = false)))
    }

    @Test fun activeFiniteGoalRefusesASecondSubmission() {
        assertEquals("ESP 任务执行中",
            RemoteFiniteGoalGate.refusal(ready().copy(goalActive = true)))
    }

    @Test fun unlinkedHostAndStaleTelemetryRefuseSubmission() {
        assertEquals("未连接 Host",
            RemoteFiniteGoalGate.refusal(ready().copy(activeLink = "NONE")))
        assertEquals("ESP 遥测未就绪",
            RemoteFiniteGoalGate.refusal(ready().copy(telemetryFresh = false)))
    }

    @Test fun armedEspRefusesSubmissionLikeTheEspReadyToSubmitCheck() {
        assertEquals("ESP 已 ARM / 手控占用中",
            RemoteFiniteGoalGate.refusal(ready().copy(armed = true)))
    }

    @Test fun invalidParametersRefuseSubmission() {
        assertEquals("任务参数不完整或超出编码上限",
            RemoteFiniteGoalGate.refusal(ready().copy(parametersValid = false)))
    }

    @Test fun unsettledSubmissionCannotBeRepeated() {
        assertEquals("上一任务尚未结算",
            RemoteFiniteGoalGate.refusal(ready().copy(inFlight = true)))
    }

    @Test fun inFlightGuardRejectsARepeatedSubmitUntilItSettles() {
        val guard = SubmitInFlight(settleTimeoutMs = 5_000L)
        assertTrue(guard.tryBegin(100L))
        assertFalse("a second tap while the first is unsettled", guard.tryBegin(200L))
        assertTrue(guard.isInFlight(300L))
        guard.settle()
        assertFalse(guard.isInFlight(400L))
        assertTrue(guard.tryBegin(500L))
    }

    @Test fun aLostAckExpiresSoTheConsoleDoesNotStayLocked() {
        val guard = SubmitInFlight(settleTimeoutMs = 5_000L)
        assertTrue(guard.tryBegin(1_000L))
        assertTrue(guard.isInFlight(1_000L + 4_999L))
        assertFalse(guard.isInFlight(1_000L + 5_000L))
        assertTrue(guard.tryBegin(1_000L + 5_000L))
    }
}
