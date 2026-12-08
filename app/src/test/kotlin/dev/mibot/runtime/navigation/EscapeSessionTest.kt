package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S5 状态机 / 真锁存 / 门禁的纯 JVM 单测。
 *
 * 覆盖：双开关默认关、四级门禁禁止跳级、九个状态的主干迁移、五个锁存原因、遥控抢占不锁存且
 * 松手不恢复、单键解 latch 不续跑、预算与证据/停稳超时。全部显式输入，不读时钟、不连设备。
 */
class EscapeSessionTest {

    private val settings = EscapeSessionSettings()

    private fun groundGate(
        level: EscapeEnableLevel = EscapeEnableLevel.GATE_2_GROUND,
        manual: Boolean = true,
        auto: Boolean = false,
        master: Boolean = false,
        demonstrated: Set<EscapeEnableLevel> = setOf(
            EscapeEnableLevel.GATE_0_MERGED,
            EscapeEnableLevel.GATE_1_BENCH,
            EscapeEnableLevel.GATE_2_GROUND,
        ),
    ) = EscapeGateState(
        level = level,
        manualTriggerEnabled = manual,
        autoUpgradeEnabled = auto,
        globalAutonomyEnabled = master,
        demonstrated = demonstrated,
    )

    private fun started(): EscapeSessionState =
        EscapeSession.start(groundGate(), EscapeTrigger.MANUAL_GROUND, 0L).state

    /** 走到 `ESC_SEG_POLL`，累计 1 段。 */
    private fun polling(): EscapeSessionState {
        var state = started()
        state = EscapeSession.reduce(
            state, EscapeSessionEvent.EntryEvidence(null), 100L,
        ).state
        state = EscapeSession.reduce(
            state, EscapeSessionEvent.PlanProduced(true, "ROT 30"), 200L,
        ).state
        state = EscapeSession.reduce(state, EscapeSessionEvent.StepStarted, 300L).state
        return state
    }

    /** 走到 `ESC_SETTLE_VERIFY`。 */
    private fun settling(): EscapeSessionState = EscapeSession.reduce(
        polling(),
        EscapeSessionEvent.StepEnded(EscapeStepEnd.Done(EscapeGoalReason.TURN_DONE)),
        400L,
    ).state

    private fun latched(): EscapeSessionState =
        EscapeSession.reduce(polling(), EscapeSessionEvent.EStop("测试急停"), 400L).state

    private fun actionsContain(
        transition: EscapeSessionTransition,
        predicate: (EscapeSessionAction) -> Boolean,
    ): Boolean = transition.actions.any(predicate)

    // ---- 开关与四级门禁 --------------------------------------------------------------------

    @Test
    fun `both feature switches stay off by default`() {
        assertFalse(ESCAPE_MANUAL_TRIGGER_ENABLED)
        assertFalse(ESCAPE_AUTO_UPGRADE_ENABLED)
        val gate = groundGate(
            level = EscapeEnableLevel.GATE_3_AUTO,
            manual = false,
            auto = false,
            demonstrated = EscapeEnableLevel.values().toSet(),
        )
        assertTrue(
            EscapeGates.entry(gate, EscapeTrigger.MANUAL_GROUND) is EscapeGateVerdict.Refused,
        )
        assertTrue(
            EscapeGates.entry(gate, EscapeTrigger.AUTO_GROUND) is EscapeGateVerdict.Refused,
        )
    }

    @Test
    fun `gate 0 allows only shadow and refuses bench or ground`() {
        val gate = EscapeGateState()
        val shadow = EscapeGates.entry(gate, EscapeTrigger.SHADOW)
        assertTrue(shadow is EscapeGateVerdict.Allowed && shadow.shadowOnly)
        assertTrue(EscapeGates.entry(gate, EscapeTrigger.BENCH) is EscapeGateVerdict.Refused)
        assertTrue(EscapeGates.entry(gate, EscapeTrigger.MANUAL_GROUND) is EscapeGateVerdict.Refused)
    }

    @Test
    fun `ground manual trigger needs gate 2 and its switch`() {
        val tooLow = groundGate(
            level = EscapeEnableLevel.GATE_1_BENCH, manual = true,
        )
        assertEquals(
            "GATE_TOO_LOW",
            (EscapeGates.entry(tooLow, EscapeTrigger.MANUAL_GROUND) as EscapeGateVerdict.Refused).code,
        )
        val switchOff = groundGate(manual = false)
        assertEquals(
            "FEATURE_SWITCH_OFF",
            (EscapeGates.entry(switchOff, EscapeTrigger.MANUAL_GROUND) as EscapeGateVerdict.Refused).code,
        )
        assertTrue(
            EscapeGates.entry(groundGate(), EscapeTrigger.MANUAL_GROUND) is EscapeGateVerdict.Allowed,
        )
    }

    @Test
    fun `auto upgrade needs gate 3 plus its switch plus the global autonomy master`() {
        val autoGate = { auto: Boolean, master: Boolean ->
            groundGate(
                level = EscapeEnableLevel.GATE_3_AUTO,
                auto = auto,
                master = master,
                demonstrated = EscapeEnableLevel.values().toSet(),
            )
        }
        assertEquals(
            "FEATURE_SWITCH_OFF",
            (EscapeGates.entry(autoGate(false, true), EscapeTrigger.AUTO_GROUND)
                as EscapeGateVerdict.Refused).code,
        )
        assertEquals(
            "AUTONOMY_MASTER_OFF",
            (EscapeGates.entry(autoGate(true, false), EscapeTrigger.AUTO_GROUND)
                as EscapeGateVerdict.Refused).code,
        )
        assertTrue(
            EscapeGates.entry(autoGate(true, true), EscapeTrigger.AUTO_GROUND)
                is EscapeGateVerdict.Allowed,
        )
    }

    @Test
    fun `gate levels cannot be skipped`() {
        val gate = EscapeGateState()
        val skipped = EscapeGates.advance(gate, EscapeEnableLevel.GATE_2_GROUND, demonstrated = true)
        assertEquals(
            "GATE_SKIP_FORBIDDEN",
            (skipped as EscapeGateChange.Refused).code,
        )
        val step = EscapeGates.advance(gate, EscapeEnableLevel.GATE_1_BENCH, demonstrated = true)
        assertEquals(
            EscapeEnableLevel.GATE_1_BENCH,
            (step as EscapeGateChange.Changed).gate.level,
        )
    }

    @Test
    fun `gate levels need real evidence and the matching switch`() {
        val gate = EscapeGateState()
        assertEquals(
            "GATE_NOT_DEMONSTRATED",
            (EscapeGates.advance(gate, EscapeEnableLevel.GATE_1_BENCH, demonstrated = false)
                as EscapeGateChange.Refused).code,
        )
        val bench = (EscapeGates.advance(gate, EscapeEnableLevel.GATE_1_BENCH, true)
            as EscapeGateChange.Changed).gate
        assertEquals(
            "FEATURE_SWITCH_OFF",
            (EscapeGates.advance(bench, EscapeEnableLevel.GATE_2_GROUND, true)
                as EscapeGateChange.Refused).code,
        )
        val armed = bench.copy(manualTriggerEnabled = true)
        val ground = (EscapeGates.advance(armed, EscapeEnableLevel.GATE_2_GROUND, true)
            as EscapeGateChange.Changed).gate
        assertEquals(
            "FEATURE_SWITCH_OFF",
            (EscapeGates.advance(ground, EscapeEnableLevel.GATE_3_AUTO, true)
                as EscapeGateChange.Refused).code,
        )
    }

    @Test
    fun `start with default gates cancels without any motion action`() {
        val transition = EscapeSession.start(
            EscapeGateState(), EscapeTrigger.MANUAL_GROUND, 0L,
        )
        assertEquals(EscapeState.CANCELLED, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.Refused })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.DispatchStep })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.Latched })
    }

    @Test
    fun `shadow mode never enters a motion session`() {
        val transition = EscapeSession.start(
            EscapeGateState(), EscapeTrigger.SHADOW, 0L,
        )
        assertEquals(EscapeState.CANCELLED, transition.state.state)
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.RequestEvidence })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.DispatchStep })
    }

    @Test
    fun `an allowed start enters entry check and asks for evidence`() {
        val transition = EscapeSession.start(
            groundGate(), EscapeTrigger.MANUAL_GROUND, 5L,
        )
        assertEquals(EscapeState.ENTRY_CHECK, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.RequestEvidence })
        assertEquals(5L, transition.state.startedAtMs)
    }

    // ---- 证据 / 规划 ------------------------------------------------------------------------

    @Test
    fun `missing entry evidence waits and then latches evidence lost`() {
        var transition = EscapeSession.reduce(
            started(),
            EscapeSessionEvent.EntryEvidence(EscapeEvidenceRefusal.SWEEP_NOT_FRESH),
            100L,
        )
        assertEquals(EscapeState.EVIDENCE_WAIT, transition.state.state)

        transition = EscapeSession.reduce(
            transition.state,
            EscapeSessionEvent.Tick(settings.evidenceWaitMs + 100L),
            settings.evidenceWaitMs + 100L,
        )
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertEquals(EscapeLatchReason.ESCAPE_EVIDENCE_LOST, transition.state.latchReason)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.StopAndHold })
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.Latched })
    }

    @Test
    fun `evidence recovery plans the first sector`() {
        var transition = EscapeSession.reduce(
            started(),
            EscapeSessionEvent.EntryEvidence(EscapeEvidenceRefusal.ESP_STATUS_STALE),
            100L,
        )
        transition = EscapeSession.reduce(transition.state, EscapeSessionEvent.EvidenceReady, 200L)
        assertEquals(EscapeState.SECTOR_PLAN, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.PlanNext })
    }

    @Test
    fun `a refused plan latches no exit`() {
        var transition = EscapeSession.reduce(
            started(), EscapeSessionEvent.EntryEvidence(null), 100L,
        )
        transition = EscapeSession.reduce(
            transition.state, EscapeSessionEvent.PlanProduced(false, "12 扇区全堵"), 200L,
        )
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertEquals(EscapeLatchReason.ESCAPE_NO_EXIT, transition.state.latchReason)
    }

    @Test
    fun `a produced plan dispatches exactly through submit then poll`() {
        var transition = EscapeSession.reduce(
            started(), EscapeSessionEvent.EntryEvidence(null), 100L,
        )
        transition = EscapeSession.reduce(
            transition.state, EscapeSessionEvent.PlanProduced(true, "ROT 30"), 200L,
        )
        assertEquals(EscapeState.SEG_SUBMIT, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.DispatchStep })

        transition = EscapeSession.reduce(transition.state, EscapeSessionEvent.StepStarted, 300L)
        assertEquals(EscapeState.SEG_POLL, transition.state.state)
        assertEquals(1, transition.state.segmentsDispatched)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.PollStep })
    }

    @Test
    fun `a refused pre-dispatch evidence gate returns to evidence wait without latching`() {
        var state = EscapeSession.reduce(
            started(), EscapeSessionEvent.EntryEvidence(null), 100L,
        ).state
        state = EscapeSession.reduce(
            state, EscapeSessionEvent.PlanProduced(true, "ROT 30"), 200L,
        ).state
        assertEquals(EscapeState.SEG_SUBMIT, state.state)

        val transition = EscapeSession.reduce(
            state,
            EscapeSessionEvent.StepEnded(EscapeStepEnd.NotDispatched("证据门未通过")),
            300L,
        )
        assertEquals(EscapeState.EVIDENCE_WAIT, transition.state.state)
        assertNull(transition.state.latchReason)
        assertEquals(0, transition.state.segmentsDispatched)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.RequestEvidence })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.Latched })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.StopAndHold })
    }

    // ---- 单步终局与停稳 --------------------------------------------------------------------

    @Test
    fun `done step verifies settle and exit clear succeeds`() {
        var transition = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(EscapeStepEnd.Done(EscapeGoalReason.TURN_DONE)),
            400L,
        )
        assertEquals(EscapeState.SETTLE_VERIFY, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.VerifySettle })

        transition = EscapeSession.reduce(
            transition.state, EscapeSessionEvent.Settled(EscapeSettleResult.ExitClear), 500L,
        )
        assertEquals(EscapeState.SUCCEEDED, transition.state.state)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.Succeeded })
    }

    @Test
    fun `short step still verifies on a fresh frame`() {
        val transition = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(EscapeStepEnd.Short(EscapeGoalReason.ARC_SHORT)),
            400L,
        )
        assertEquals(EscapeState.SETTLE_VERIFY, transition.state.state)
        assertTrue(transition.state.lastStepShort)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.VerifySettle })
    }

    @Test
    fun `blocked again re-plans with the blacklisted sector`() {
        val transition = EscapeSession.reduce(
            settling(),
            EscapeSessionEvent.Settled(EscapeSettleResult.BlockedAgain(3)),
            500L,
        )
        assertEquals(EscapeState.SECTOR_PLAN, transition.state.state)
        assertTrue(transition.state.failedSectors.contains(3))
        val plan = transition.actions.filterIsInstance<EscapeSessionAction.PlanNext>().single()
        assertTrue(plan.failedSectors.contains(3))
    }

    @Test
    fun `slip and unconfirmed steps latch and stop`() {
        val slipped = EscapeSession.reduce(
            settling(), EscapeSessionEvent.Settled(EscapeSettleResult.Slip), 500L,
        )
        assertEquals(EscapeState.LATCHED, slipped.state.state)
        assertEquals(EscapeLatchReason.ESCAPE_SLIP, slipped.state.latchReason)
        assertTrue(actionsContain(slipped) { it is EscapeSessionAction.StopAndHold })

        val unconfirmed = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(EscapeStepEnd.Unconfirmed("轮询超时")),
            400L,
        )
        assertEquals(EscapeLatchReason.ESCAPE_SLIP, unconfirmed.state.latchReason)
    }

    @Test
    fun `stopped without estop cancels while stored estop latches`() {
        val cancelled = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(
                EscapeStepEnd.Aborted(EscapeGoalReason.STOPPED), estopLatched = false,
            ),
            400L,
        )
        assertEquals(EscapeState.CANCELLED, cancelled.state.state)
        assertNull(cancelled.state.latchReason)
        assertTrue(actionsContain(cancelled) { it is EscapeSessionAction.CancelGoal })

        val latchedStop = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(
                EscapeStepEnd.Aborted(EscapeGoalReason.STOPPED), estopLatched = true,
            ),
            400L,
        )
        assertEquals(EscapeState.LATCHED, latchedStop.state.state)
        assertEquals(EscapeLatchReason.ESTOP, latchedStop.state.latchReason)
    }

    @Test
    fun `expired or imu-lost steps latch their own reasons`() {
        val expired = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(EscapeStepEnd.Aborted(EscapeGoalReason.GOAL_EXPIRED)),
            400L,
        )
        assertEquals(EscapeLatchReason.ESCAPE_SLIP, expired.state.latchReason)

        val imu = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(EscapeStepEnd.Aborted(EscapeGoalReason.IMU_LOST)),
            400L,
        )
        assertEquals(EscapeLatchReason.ESCAPE_EVIDENCE_LOST, imu.state.latchReason)
    }

    @Test
    fun `firmware estop rejection latches estop`() {
        val transition = EscapeSession.reduce(
            polling(),
            EscapeSessionEvent.StepEnded(
                EscapeStepEnd.Refused(EscapeRejectCode.ESTOP_LATCHED, "ESTOP_LATCHED"),
            ),
            400L,
        )
        assertEquals(EscapeLatchReason.ESTOP, transition.state.latchReason)
    }

    @Test
    fun `settle timeout latches slip`() {
        val at = settings.settleWaitMs + 400L
        val transition = EscapeSession.reduce(settling(), EscapeSessionEvent.Tick(at), at)
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertEquals(EscapeLatchReason.ESCAPE_SLIP, transition.state.latchReason)
    }

    // ---- 抢占 / 锁存 / 预算 ----------------------------------------------------------------

    @Test
    fun `remote takeover cancels without latching and release never resumes`() {
        var transition = EscapeSession.reduce(polling(), EscapeSessionEvent.RemoteTakeover, 400L)
        assertEquals(EscapeState.CANCELLED, transition.state.state)
        assertNull(transition.state.latchReason)
        assertTrue(actionsContain(transition) { it is EscapeSessionAction.CancelGoal })
        assertFalse(actionsContain(transition) { it is EscapeSessionAction.Latched })

        val released = EscapeSession.reduce(transition.state, EscapeSessionEvent.TakeoverReleased, 500L)
        assertEquals(EscapeState.CANCELLED, released.state.state)
        assertTrue(released.actions.isEmpty())
    }

    @Test
    fun `clear latch requires operator confirmation and never resumes`() {
        val state = latched()
        val ignored = EscapeSession.reduce(state, EscapeSessionEvent.ClearLatch(false), 500L)
        assertEquals(EscapeState.LATCHED, ignored.state.state)
        assertTrue(ignored.actions.isEmpty())

        val cleared = EscapeSession.reduce(state, EscapeSessionEvent.ClearLatch(true), 600L)
        assertEquals(EscapeState.CANCELLED, cleared.state.state)
        assertNull(cleared.state.latchReason)
        assertFalse(actionsContain(cleared) { it is EscapeSessionAction.DispatchStep })
        assertFalse(actionsContain(cleared) { it is EscapeSessionAction.PlanNext })
        assertFalse(actionsContain(cleared) { it is EscapeSessionAction.RequestEvidence })
    }

    @Test
    fun `latched sessions ignore new evidence and plans`() {
        var transition = EscapeSession.reduce(
            latched(), EscapeSessionEvent.EntryEvidence(null), 500L,
        )
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertTrue(transition.actions.isEmpty())

        transition = EscapeSession.reduce(
            transition.state, EscapeSessionEvent.PlanProduced(true), 600L,
        )
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertTrue(transition.actions.isEmpty())
    }

    @Test
    fun `estop from any active state latches`() {
        for (state in listOf(polling(), settling())) {
            val transition = EscapeSession.reduce(state, EscapeSessionEvent.EStop(), 700L)
            assertEquals(EscapeState.LATCHED, transition.state.state)
            assertEquals(EscapeLatchReason.ESTOP, transition.state.latchReason)
        }
    }

    @Test
    fun `segment budget exhausts into a latch`() {
        val tight = EscapeSessionSettings(maxSegments = 1)
        val transition = EscapeSession.reduce(polling(), EscapeSessionEvent.Tick(400L), 400L, tight)
        assertEquals(EscapeState.LATCHED, transition.state.state)
        assertEquals(EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, transition.state.latchReason)
    }

    @Test
    fun `session time budget exhausts into a latch`() {
        val tight = EscapeSessionSettings(maxSessionMs = 1_000L)
        val transition = EscapeSession.reduce(polling(), EscapeSessionEvent.Tick(1_000L), 1_000L, tight)
        assertEquals(EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, transition.state.latchReason)
    }

    @Test
    fun `a settled budget result latches budget exhausted`() {
        val transition = EscapeSession.reduce(
            settling(), EscapeSessionEvent.Settled(EscapeSettleResult.BudgetExhausted), 500L,
        )
        assertEquals(EscapeLatchReason.ESCAPE_BUDGET_EXHAUSTED, transition.state.latchReason)
    }

    @Test
    fun `success is terminal and never restarts itself`() {
        var state = EscapeSession.reduce(
            settling(), EscapeSessionEvent.Settled(EscapeSettleResult.ExitClear), 500L,
        ).state
        assertEquals(EscapeState.SUCCEEDED, state.state)
        val after = EscapeSession.reduce(state, EscapeSessionEvent.EvidenceReady, 600L)
        assertEquals(EscapeState.SUCCEEDED, after.state.state)
        assertTrue(after.actions.isEmpty())
        state = after.state
        assertTrue(
            EscapeSession.reduce(state, EscapeSessionEvent.StepStarted, 700L).actions.isEmpty(),
        )
    }
}
