package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S3 单步派发与轮询对账器的纯 JVM 单测。
 *
 * 覆盖：单段命令构造、低 PWM 上限、同步回执三态、按 id 对账、最多重提 1 次、截止硬门、
 * 断链不重发/不提前停（T7 方案 A）、终态 reason 映射与身份围栏。全部显式输入，不读时钟、不连设备。
 */
class EscapeDispatchTest {

    private val policy = EscapeDispatchPolicy()

    private fun planned(
        step: EspFiniteGoal.Step = EspFiniteGoal.Step.Turn(30),
        goalId: Int = 41,
        deadlineAfterMs: Long = 10_000L,
    ): EscapePlannedStep = EscapePlannedStep(
        goalId = goalId,
        step = step,
        budgetMs = EspFiniteGoal.budgetMs(listOf(step)),
        deadlineMsAfterDispatch = deadlineAfterMs,
    )

    private fun ready(
        step: EspFiniteGoal.Step = EspFiniteGoal.Step.Turn(30),
        goalId: Int = 41,
        deadlineAfterMs: Long = 10_000L,
    ): EscapeDispatchState {
        val state = EscapeDispatch.prepare(planned(step, goalId, deadlineAfterMs))
        assertNotNull(state)
        return state!!
    }

    private fun begun(
        step: EspFiniteGoal.Step = EspFiniteGoal.Step.Turn(30),
        nowMs: Long = 1_000L,
    ): EscapeDispatchState {
        val decision = EscapeDispatch.begin(
            ready(step),
            EscapeFence(boot = 9L, stopCounter = 3L),
            nowMs,
            evidenceGatePassed = true,
        )
        assertTrue(decision.action is EscapeDispatchAction.Submit)
        return decision.state
    }

    private fun running(boot: Long = 9L, id: Int = 41) =
        EscapeGoalStatus(boot = boot, id = id, found = true, running = true, finished = false)

    private fun finished(
        reason: String,
        success: Boolean,
        boot: Long = 9L,
        id: Int = 41,
    ) = EscapeGoalStatus(
        boot = boot, id = id, found = true, running = false, finished = true,
        success = success, reason = reason,
    )

    private fun absent(boot: Long = 9L, id: Int = 41) =
        EscapeGoalStatus(boot = boot, id = id, found = false, running = false, finished = false)

    // ---- 构造与派发 ------------------------------------------------------------------------

    @Test
    fun `prepare builds one single-segment command and never a TASK`() {
        val state = ready(EspFiniteGoal.Step.Move(-150, 60))
        assertEquals("MOVE -150 60 41", state.command)
        assertFalse(state.command.startsWith("TASK"))
        assertEquals(EscapeDispatchPhase.READY, state.phase)
        assertEquals(0, state.submitAttempts)
    }

    @Test
    fun `prepare rejects pwm above the firmware low cap`() {
        assertNull(EscapeDispatch.prepare(planned(EspFiniteGoal.Step.Move(-150, 200))))
        assertNull(
            EscapeDispatch.prepare(
                planned(EspFiniteGoal.Step.Arc(300, 30, -200)),
            ),
        )
        assertNotNull(
            EscapeDispatch.prepare(
                planned(EspFiniteGoal.Step.Arc(300, 30, -ESCAPE_FIRMWARE_LOW_PWM_CAP)),
            ),
        )
    }

    @Test
    fun `prepare rejects non-positive goal id and out-of-range deadline`() {
        assertNull(EscapeDispatch.prepare(planned(goalId = 0)))
        assertNull(EscapeDispatch.prepare(planned(goalId = -3)))
        assertNull(EscapeDispatch.prepare(planned(deadlineAfterMs = 1_000L)))
        assertNull(EscapeDispatch.prepare(planned(deadlineAfterMs = 600_001L)))
    }

    @Test
    fun `begin fixes the fence and the absolute deadline and submits exactly once`() {
        val first = EscapeDispatch.begin(
            ready(), EscapeFence(boot = 9L, stopCounter = 3L), 1_000L,
            evidenceGatePassed = true,
        )
        val submit = first.action as EscapeDispatchAction.Submit
        assertEquals(41, submit.goalId)
        assertFalse(submit.resubmit)
        assertEquals(9L, submit.boot)
        assertEquals(3L, submit.stopCounter)
        assertEquals(1_000L, first.state.dispatchedAtMs)
        assertEquals(11_000L, first.state.deadlineAtMs)
        assertEquals(1, first.state.submitAttempts)

        val again = EscapeDispatch.begin(
            first.state, EscapeFence(boot = 9L, stopCounter = 3L), 1_100L,
            evidenceGatePassed = true,
        )
        assertNull(again.action)
    }

    @Test
    fun `begin without a fresh evidence gate dispatches nothing`() {
        val decision = EscapeDispatch.begin(
            ready(), EscapeFence(boot = 9L, stopCounter = 3L), 1_000L,
            evidenceGatePassed = false,
        )
        assertNull(decision.action?.let { it as? EscapeDispatchAction.Submit })
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.NotDispatched)
        assertFalse(finish.stopNow)
        assertEquals(EscapeDispatchPhase.TERMINAL, decision.state.phase)
        assertEquals(0, decision.state.submitAttempts)
    }

    @Test
    fun `begin refuses an invalid fence without submitting`() {
        val decision = EscapeDispatch.begin(
            ready(), EscapeFence(boot = 0L, stopCounter = null), 1_000L,
            evidenceGatePassed = true,
        )
        assertNull(decision.action?.let { it as? EscapeDispatchAction.Submit })
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.NotDispatched)
        assertFalse(finish.stopNow)
        assertEquals(EscapeDispatchPhase.TERMINAL, decision.state.phase)
    }

    // ---- 回执与轮询 ------------------------------------------------------------------------

    @Test
    fun `accepted submission polls by id and a done reason ends without a stop`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        assertEquals(EscapeDispatchPhase.POLL, decision.state.phase)
        assertEquals(41, (decision.action as EscapeDispatchAction.Poll).goalId)

        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(running()), 1_200L)
        assertNull(decision.action)

        decision = EscapeDispatch.decide(
            decision.state, EscapeDispatchEvent.Polled(finished("TURN_DONE", true)), 1_300L,
        )
        val finish = decision.action as EscapeDispatchAction.Finish
        assertEquals(EscapeStepEnd.Done(EscapeGoalReason.TURN_DONE), finish.end)
        assertFalse(finish.stopNow)
        assertFalse(finish.stopOnReconnect)
    }

    @Test
    fun `unknown acknowledgement reconciles by id instead of resending`() {
        val decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.UNKNOWN, 9L, "TRANSPORT_UNCONFIRMED"),
            ),
            1_100L,
        )
        assertEquals(EscapeDispatchPhase.RECONCILE, decision.state.phase)
        assertEquals(41, (decision.action as EscapeDispatchAction.Poll).goalId)
        assertEquals(1, decision.state.submitAttempts)
    }

    @Test
    fun `rejected submission ends refused without a stop`() {
        val decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.REJECTED, 9L, "ESTOP_LATCHED"),
            ),
            1_100L,
        )
        val finish = decision.action as EscapeDispatchAction.Finish
        assertEquals(
            EscapeStepEnd.Refused(EscapeRejectCode.ESTOP_LATCHED, "ESTOP_LATCHED"),
            finish.end,
        )
        assertFalse(finish.stopNow)
        assertEquals(EscapeDispatchPhase.TERMINAL, decision.state.phase)
    }

    @Test
    fun `accepted goal that disappears from the ring ends unconfirmed with a stop`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(absent()), 1_200L)
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertTrue(finish.stopNow)
    }

    @Test
    fun `a boot change while polling ends unconfirmed with a stop`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(
            decision.state,
            EscapeDispatchEvent.Polled(running(boot = 10L)),
            1_200L,
        )
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertTrue(finish.stopNow)
    }

    @Test
    fun `a malformed poll response is never treated as success`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        val both = EscapeGoalStatus(
            boot = 9L, id = 41, found = true, running = true, finished = true,
            success = true, reason = "TURN_DONE",
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(both), 1_200L)
        assertTrue((decision.action as EscapeDispatchAction.Finish).end is EscapeStepEnd.Unconfirmed)
    }

    // ---- 对账与重提 ------------------------------------------------------------------------

    @Test
    fun `the same goal id is resubmitted once only after absence is proven`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.UNKNOWN, 9L, "TRANSPORT_UNCONFIRMED"),
            ),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(absent()), 1_200L)

        // 宽限内不重提。
        decision = EscapeDispatch.decide(
            decision.state, EscapeDispatchEvent.Tick(EscapeFence(9L, 3L)), 2_000L,
        )
        assertNull(decision.action)

        // 宽限过后允许一次重提，且复用同一 id / 围栏。
        decision = EscapeDispatch.decide(
            decision.state, EscapeDispatchEvent.Tick(EscapeFence(9L, 3L)), 3_300L,
        )
        val submit = decision.action as EscapeDispatchAction.Submit
        assertTrue(submit.resubmit)
        assertEquals(41, submit.goalId)
        assertEquals("ROT 30 41", submit.command)
        assertEquals(2, decision.state.submitAttempts)
        // 重提不延长绝对截止。
        assertEquals(11_000L, decision.state.deadlineAtMs)

        // 第二次对账仍不存在：不再重提。
        decision = EscapeDispatch.decide(
            decision.state,
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.UNKNOWN, 9L, "TRANSPORT_UNCONFIRMED"),
            ),
            3_400L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(absent()), 3_500L)
        decision = EscapeDispatch.decide(
            decision.state, EscapeDispatchEvent.Tick(EscapeFence(9L, 3L)), 5_600L,
        )
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertFalse(finish.stopNow)
        assertEquals(2, decision.state.submitAttempts)
    }

    @Test
    fun `a changed fence during reconciliation forbids the resubmit`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.UNKNOWN, 9L, "TRANSPORT_UNCONFIRMED"),
            ),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(absent()), 1_200L)
        decision = EscapeDispatch.decide(
            decision.state, EscapeDispatchEvent.Tick(EscapeFence(9L, 4L)), 3_300L,
        )
        assertNull(decision.action?.let { it as? EscapeDispatchAction.Submit })
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertTrue(finish.stopNow)
        assertEquals(1, decision.state.submitAttempts)
    }

    @Test
    fun `reconciliation without a fence never resubmits`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(
                EscapeSubmitReport(EscapeSubmitOutcome.UNKNOWN, 9L, "TRANSPORT_UNCONFIRMED"),
            ),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(absent()), 1_200L)
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Tick(null), 3_300L)
        assertNull(decision.action?.let { it as? EscapeDispatchAction.Submit })
        assertTrue((decision.action as EscapeDispatchAction.Finish).end is EscapeStepEnd.Unconfirmed)
    }

    // ---- 截止与断链（T7 方案 A） -----------------------------------------------------------

    @Test
    fun `the step deadline ends the step and stops even without a final poll`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Tick(), 11_000L)
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertTrue(finish.stopNow)
        assertFalse(finish.stopOnReconnect)
    }

    @Test
    fun `link loss neither resends nor stops before the step deadline`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.LinkLost, 1_200L)
        assertNull(decision.action)
        assertTrue(decision.state.linkLost)

        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Tick(null), 2_000L)
        assertNull(decision.action)
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Polled(null), 2_100L)
        assertNull(decision.action)
        assertEquals(1, decision.state.submitAttempts)
    }

    @Test
    fun `expiry while the link is down defers the stop to reconnect`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.LinkLost, 1_200L)
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.Tick(null), 11_000L)
        val finish = decision.action as EscapeDispatchAction.Finish
        assertTrue(finish.end is EscapeStepEnd.Unconfirmed)
        assertFalse(finish.stopNow)
        assertTrue(finish.stopOnReconnect)
        assertTrue(decision.state.stopPending)
    }

    @Test
    fun `reconnect polls the original id and never resubmits`() {
        var decision = EscapeDispatch.decide(
            begun(),
            EscapeDispatchEvent.SubmitReported(EscapeSubmitReport(EscapeSubmitOutcome.ACCEPTED, 9L, "ROT")),
            1_100L,
        )
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.LinkLost, 1_200L)
        decision = EscapeDispatch.decide(decision.state, EscapeDispatchEvent.LinkRestored, 1_300L)
        assertNull(decision.action?.let { it as? EscapeDispatchAction.Submit })
        assertEquals(41, (decision.action as EscapeDispatchAction.Poll).goalId)
        assertFalse(decision.state.linkLost)
    }

    // ---- 终态 reason 映射 ------------------------------------------------------------------

    @Test
    fun `spec terminal reasons map to their real classification`() {
        assertEquals(
            EscapeStepEnd.Done(EscapeGoalReason.ARC_DONE),
            EscapeDispatch.endFromStatus(finished("ARC_DONE", true)),
        )
        assertEquals(
            EscapeStepEnd.Short(EscapeGoalReason.ARC_SHORT),
            EscapeDispatch.endFromStatus(finished("ARC_SHORT", false)),
        )
        assertEquals(
            EscapeStepEnd.Done(EscapeGoalReason.RUN_DONE),
            EscapeDispatch.endFromStatus(finished("RUN_DONE", true)),
        )
        assertEquals(
            EscapeStepEnd.Short(EscapeGoalReason.RUN_SHORT),
            EscapeDispatch.endFromStatus(finished("RUN_SHORT", false)),
        )
        assertEquals(
            EscapeStepEnd.Done(EscapeGoalReason.TURN_DONE),
            EscapeDispatch.endFromStatus(finished("TURN_DONE", true)),
        )
        assertEquals(
            EscapeStepEnd.Short(EscapeGoalReason.TURN_SHORT),
            EscapeDispatch.endFromStatus(finished("TURN_SHORT", false)),
        )
        assertEquals(
            EscapeStepEnd.Aborted(EscapeGoalReason.STOPPED),
            EscapeDispatch.endFromStatus(finished("STOPPED", false)),
        )
        assertEquals(
            EscapeStepEnd.Aborted(EscapeGoalReason.GOAL_EXPIRED),
            EscapeDispatch.endFromStatus(finished("GOAL_EXPIRED", false)),
        )
        assertEquals(
            EscapeStepEnd.Aborted(EscapeGoalReason.IMU_LOST),
            EscapeDispatch.endFromStatus(finished("IMU_LOST", false)),
        )
        assertEquals(
            EscapeStepEnd.Cancelled(EscapeGoalReason.DRIVE_PREEMPT),
            EscapeDispatch.endFromStatus(finished("DRIVE_PREEMPT", false)),
        )
    }

    @Test
    fun `contradictory success and reason are never reported as done`() {
        assertTrue(
            EscapeDispatch.endFromStatus(finished("STOPPED", true)) is EscapeStepEnd.Unconfirmed,
        )
        assertEquals(
            EscapeStepEnd.Short(EscapeGoalReason.TURN_DONE),
            EscapeDispatch.endFromStatus(finished("TURN_DONE", false)),
        )
        assertEquals(
            EscapeStepEnd.Done(EscapeGoalReason.UNKNOWN),
            EscapeDispatch.endFromStatus(finished("SOMETHING_NEW", true)),
        )
        assertEquals(
            EscapeStepEnd.Aborted(EscapeGoalReason.UNKNOWN),
            EscapeDispatch.endFromStatus(finished("SOMETHING_NEW", false)),
        )
    }
}
