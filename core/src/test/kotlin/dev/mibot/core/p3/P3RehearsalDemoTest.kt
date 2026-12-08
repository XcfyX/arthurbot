package dev.mibot.core.p3

import dev.mibot.core.p3.P3Demos.Snapshot

import dev.mibot.core.p3.P3Demos.Verdict
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression for the P3 rehearsal, run against the real Runtime stack.
 *
 * Demo 4 is the point of the suite: a link that goes silent mid-goal must be **reported as a failure**.
 * [feedbackLossUnderBrokenJudge] models the tempting wrong implementation — treat a non-answer as "the
 * move finished" — and this test proves the real judge fails it, so the criterion is not vacuous.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class P3RehearsalDemoTest {

    /** Demo 1 on virtual time: the Runtime's own watch and the endpoint share the test scheduler. */
    @Test
    fun `demo 1 drives 20 cm through the Runtime`() = runTest {
        val clock = clockOf()
        val snapshot = P3Demos.run(P3Demos.ALL[0], this, clock)
        val report = P3Demos.judgeForward(snapshot)
        assertEquals(Verdict.PASS, report.verdict, report.line())
        assertEquals(0.20, snapshot.poseAfterM - snapshot.poseBeforeM, 0.005)
        assertEquals("SOFTWARE_SIM", snapshot.source, "demo evidence must be labelled simulated")
    }

    @Test
    fun `demo 2 turns left 90 degrees through the Runtime`() = runTest {
        val clock = clockOf()
        val snapshot = P3Demos.run(P3Demos.ALL[1], this, clock)
        val report = P3Demos.judgeTurn(snapshot)
        assertEquals(Verdict.PASS, report.verdict, report.line())
        assertEquals(Math.toRadians(90.0), snapshot.headingAfterRad - snapshot.headingBeforeRad, Math.toRadians(1.0))
    }

    /**
     * Demo 3 on the real stack. The AI-motion integration makes the Runtime publish the stopped run's
     * own result (CANCELLED, a new task result sequence, and how many steps remain), and the count-goal
     * body publishes its stop phase, so the request produces the post-request evidence the criterion
     * asks for and the demo must PASS. The old test accepted either PASS or the "unconfirmed" FAIL by
     * branching on the result count, so a regression that removed the evidence could stay green.
     */
    @Test
    fun `demo 3 reports a confirmed cancel on post-request evidence`() = runTest {
        val clock = clockOf()
        val snapshot = P3Demos.run(P3Demos.ALL[2], this, clock)
        assertNull(snapshot.unfinishedReason, "the STOP must happen while the goal is executing")
        assertEquals("STOPPED", snapshot.bodyState, "the Runtime's own STOP must reach the body")
        assertNotNull(snapshot.motorAtInterruptM, "the STOP run must be measured at the motor")
        assertTrue(snapshot.progressedBeforeInterrupt,
            "the goal must really have been driving when STOP was pressed: motor ${snapshot.motorAtInterruptM} m")
        assertTrue(snapshot.heldAfterInterrupt, "the body must not move after the STOP request")
        // Single verdict: the production path publishes the post-request result, its stop phase and a
        // confirmed endpoint stop. A missing result is a regression, not an acceptable alternative.
        assertEquals(1, snapshot.resultsAfterStopRequest, "a post-STOP result must be published")
        assertEquals("CANCELLED", snapshot.result)
        assertEquals("ACKNOWLEDGED", snapshot.stopPhase)
        assertEquals(true, snapshot.stopCounterAdvancedAfterStop)
        assertEquals(Verdict.PASS, P3Demos.judgeStop(snapshot).verdict,
            P3Demos.judgeStop(snapshot).line())
        assertEquals(0, snapshot.goalsSentAfterStop, "no new goal may be sent after the STOP")
    }

    /**
     * Demo 4 uses real time: its criterion is a 2 s no-progress timeout, which virtual time would skip
     * past unless the test advanced the whole mission at once.
     */
    @Test
    fun `demo 4 reports stale feedback as a failure`() = runBlocking {
        val clock = { System.nanoTime() / 1_000_000 }
        // A real dispatcher, not the blocking test thread: the Runtime and its task need to interleave.
        val scope = CoroutineScope(Dispatchers.Default)
        val snapshot = P3Demos.run(P3Demos.ALL[3], scope, clock)
        val report = P3Demos.judgeFeedbackLoss(snapshot)
        assertEquals(Verdict.PASS, report.verdict, "silence must be reported, not absorbed: ${report.line()}")
        assertTrue(snapshot.result != "SUCCESS", "a silent link must never read as SUCCESS")
        // The reason may come from the Runtime's own result or from the count-goal task's detail.
        assertTrue(listOfNotNull(snapshot.detail, snapshot.taskDetail).any { it.contains("FEEDBACK_STALE") },
            "detail=${snapshot.detail} taskDetail=${snapshot.taskDetail}")
        assertEquals("LOST", snapshot.taskState)
    }

    /**
     * Demo 4's cut must come from the modelled firmware's lease TTL, not from the rehearsal calling
     * `stop()`. This runs on virtual time so the watchdog ticks are deterministic, and it asserts both
     * the TTL cut count and the endpoint's own LEASE_LAPSED report.
     */
    @Test
    fun `demo 4 firmware watchdog cuts on lease TTL without a manual stop`() = runTest {
        val clock = clockOf()
        val snapshot = P3Demos.run(P3Demos.ALL[3], this, clock)
        val report = P3Demos.judgeFeedbackLoss(snapshot)
        assertEquals(Verdict.PASS, report.verdict, report.line())
        assertEquals("LOST", snapshot.taskState)
        assertEquals("FEEDBACK_STALE", snapshot.taskDetail)
        assertTrue(snapshot.firmwareTtlCuts >= 1,
            "the firmware's own lease watchdog must cut; a manual STOP standing in for it is not a TTL test")
        assertEquals("LEASE_LAPSED", snapshot.motorAfterInterrupt?.reason,
            "the model must report its output cut by the lapsed lease")
        assertNotNull(snapshot.motorAtInterruptM)
    }

    /** NOT_RUN is not a pass: the CLI must exit non-zero, exactly like FAIL. */
    @Test
    fun `not run is a non-zero exit code`() {
        assertEquals(0, exitCodeFor(listOf(Verdict.PASS, Verdict.PASS)))
        assertEquals(1, exitCodeFor(listOf(Verdict.PASS, Verdict.NOT_RUN)))
        assertEquals(1, exitCodeFor(listOf(Verdict.FAIL, Verdict.PASS)))
    }

    /**
     * The negative control. [feedbackLossUnderBrokenJudge] feeds the judge the snapshot a wrong
     * implementation produces — the dead link read as "goal done" — and the real judge must FAIL it.
     */
    @Test
    fun `demo 4 fails under a broken implementation that reports silence as success`() = runBlocking {
        val broken = feedbackLossUnderBrokenJudge()
        assertEquals(Verdict.FAIL, broken.verdict,
            "silence silently promoted to success must not pass: ${broken.line()}")
        assertTrue(broken.detail.contains("不得视为成功"), broken.detail)
    }

    /**
     * Demos 1/2 gate on the body being STOPPED, as the report's criteria table says. A goal that
     * reports SUCCESS while the simulated output is still MOVING is a FAIL, not a completion.
     */
    @Test
    fun `demos 1 and 2 fail a success claim while the body is still moving`() {
        val moving = Snapshot(
            result = "SUCCESS", detail = "goal reported done", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = null, poseAfterM = P3Demos.FORWARD_M,
            headingBeforeRad = 0.0, headingAtInterruptRad = null, headingAfterRad = P3Demos.TURN_RAD,
            bodyState = "MOVING", source = "SOFTWARE_SIM",
            taskState = "COMPLETED", taskDetail = "ENCODER_SETTLED", stopPhase = null,
            runtimeCancelledMove = false, resultsAfterStopRequest = 0,
            stopCounterAdvancedAfterStop = null, goalsSentAfterStop = 0,
            completed = true, elapsedMs = 12_000, unfinishedReason = null,
        )
        assertEquals(Verdict.FAIL, P3Demos.judgeForward(moving).verdict, P3Demos.judgeForward(moving).line())
        assertEquals(Verdict.FAIL, P3Demos.judgeTurn(moving).verdict, P3Demos.judgeTurn(moving).line())
    }

    /** A demo that never reaches a terminal state is NOT_RUN, never PASS. */
    @Test
    fun `an unfinished run is not run`() {
        val stuck = Snapshot(
            result = null, detail = "still running", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = null, poseAfterM = 0.0,
            headingBeforeRad = 0.0, headingAtInterruptRad = null, headingAfterRad = 0.0,
            bodyState = "MOVING", source = "SOFTWARE_SIM",
            taskState = "EXECUTING", taskDetail = "ACCEPTED", stopPhase = null,
            runtimeCancelledMove = false, resultsAfterStopRequest = 0,
            stopCounterAdvancedAfterStop = null, goalsSentAfterStop = 0,
            completed = false, elapsedMs = 30_000, unfinishedReason = null,
        )
        assertEquals(Verdict.NOT_RUN, P3Demos.judgeFeedbackLoss(stuck).verdict)
        assertEquals(Verdict.NOT_RUN, P3Demos.judgeForward(stuck).verdict)
        assertEquals(Verdict.NOT_RUN, P3Demos.judgeTurn(stuck).verdict)
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(stuck).verdict,
            "a STOP whose cancel is still unconfirmed must not be counted as success")
    }

    /** A stop "confirmed" only by elapsed time has no post-request evidence and must FAIL. */
    @Test
    fun `demo 3 fails when only the clock separates the request from the stop`() {
        val noEvidence = Snapshot(
            result = "CANCELLED", detail = "Simulated body stopped", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = 0.0, poseAfterM = 0.0,
            headingBeforeRad = 0.0, headingAtInterruptRad = 0.0, headingAfterRad = 0.0,
            bodyState = "STOPPED", source = "SOFTWARE_SIM",
            taskState = "CANCELLED", taskDetail = null, stopPhase = null,
            runtimeCancelledMove = false, resultsAfterStopRequest = 0,
            stopCounterAdvancedAfterStop = false, goalsSentAfterStop = 0,
            completed = true, elapsedMs = 25_000, unfinishedReason = null,
            motorAtInterruptM = 0.0,
            motorAfterInterrupt = P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", 0.0),
            stopGoalStatusReadsAfterRequest = 1,
        )
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(noEvidence).verdict)
    }

    /**
     * Both interruption demos stop a robot that is already moving, so total displacement is expected.
     * The two halves are judged separately: it had really driven before the request (read at the
     * endpoint, because a goal stopped mid-way publishes no pose), and nothing moved after it.
     */
    @Test
    fun `an interrupted run is judged on the movement after the interruption point`() = runBlocking {
        val clock = { System.nanoTime() / 1_000_000 }
        val scope = CoroutineScope(Dispatchers.Default)
        val stopped = P3Demos.run(P3Demos.ALL[2], scope, clock)
        assertNotNull(stopped.motorAtInterruptM, "the STOP run must be measured at the motor")
        assertTrue(stopped.progressedBeforeInterrupt,
            "the goal must really have been driving when STOP was pressed: motor ${stopped.motorAtInterruptM} m")
        assertTrue(stopped.heldAfterInterrupt, "STOP must hold the robot")
        // Both channels, not just the pose: the endpoint must say the output was cut too.
        assertEquals("LEASE_LAPSED", stopped.motorAfterInterrupt?.reason,
            "the endpoint must report its output halted after STOP: ${stopped.motorAfterInterrupt}")
        assertTrue((stopped.stopGoalStatusReadsAfterRequest ?: 0) > 0,
            "the Runtime must keep reading the goal after STOP, so its output stays watched")
        assertEquals(0.0, stopped.displacementAfterInterruptM, "the published pose must not change either")
        val cut = P3Demos.run(P3Demos.ALL[3], scope, clock)
        val cutJudge = P3Demos.judgeFeedbackLoss(cut)
        assertEquals(Verdict.PASS, cutJudge.verdict, cutJudge.line())
        assertNotNull(cut.motorAtInterruptM, "the cut run must be measured at the motor")
        assertTrue(cut.progressedBeforeInterrupt,
            "the goal must really have been driving when the link dropped: motor ${cut.motorAtInterruptM} m")
        assertTrue(cut.heldAfterInterrupt, "nothing may move after the cut")
        assertEquals("LEASE_LAPSED", cut.motorAfterInterrupt?.reason,
            "the modelled firmware watchdog must have cut the output by the end: ${cut.motorAfterInterrupt}")
    }

    /**
     * The two halves of the interruption criterion are both load-bearing, and neither may stand in for
     * the other: a body that was moving and then ran on is not a confirmed cancel nor a handled fault,
     * and a run that never really started cannot prove anything by staying put.
     */
    @Test
    fun `demo 3 and demo 4 fail a body that runs on past the interruption point`() {
        fun interrupted(poseAfterM: Double, motorAtInterruptM: Double?) = Snapshot(
            result = "CANCELLED", detail = "FEEDBACK_STALE", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = 0.2, poseAfterM = poseAfterM.coerceAtLeast(0.2),
            headingBeforeRad = 0.0, headingAtInterruptRad = 0.0, headingAfterRad = 0.0,
            bodyState = "STOPPED", source = "SOFTWARE_SIM",
            taskState = "LOST", taskDetail = "FEEDBACK_STALE", stopPhase = "ACKNOWLEDGED",
            runtimeCancelledMove = true, resultsAfterStopRequest = 1,
            stopCounterAdvancedAfterStop = true, goalsSentAfterStop = 0,
            completed = true, elapsedMs = 900, unfinishedReason = null,
            motorAtInterruptM = motorAtInterruptM,
            motorAfterInterrupt = P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", 0.2),
            stopGoalStatusReadsAfterRequest = 1,
        )
        // Moved 0.2 m before the request and nothing after it: both judges pass.
        val held = interrupted(poseAfterM = 0.2, motorAtInterruptM = 0.2)
        assertEquals(Verdict.PASS, P3Demos.judgeStop(held).verdict, P3Demos.judgeStop(held).line())
        assertEquals(Verdict.PASS, P3Demos.judgeFeedbackLoss(held).verdict, P3Demos.judgeFeedbackLoss(held).line())
        // It carried on after the request: the body published more motion, so the cancel / the fault
        // was not honoured even though the endpoint later reported its output cut.
        val ran = interrupted(poseAfterM = 0.5, motorAtInterruptM = 0.2)
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(ran).verdict, P3Demos.judgeStop(ran).line())
        assertEquals(Verdict.FAIL, P3Demos.judgeFeedbackLoss(ran).verdict, P3Demos.judgeFeedbackLoss(ran).line())
        assertTrue(P3Demos.judgeStop(ran).detail.contains("STOP 后机体仍在动"), P3Demos.judgeStop(ran).line())
        assertTrue(P3Demos.judgeFeedbackLoss(ran).detail.contains("断链 后机体仍在动"),
            P3Demos.judgeFeedbackLoss(ran).line())
        // Nothing recorded that the goal was ever driving — no motor travel, and no pose change up to
        // the request point either — so "it stayed put afterwards" proves nothing at all.
        val unmeasured = interrupted(poseAfterM = 0.2, motorAtInterruptM = null)
            .copy(poseAtInterruptM = 0.0)
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(unmeasured).verdict, P3Demos.judgeStop(unmeasured).line())
        assertEquals(Verdict.FAIL, P3Demos.judgeFeedbackLoss(unmeasured).verdict,
            P3Demos.judgeFeedbackLoss(unmeasured).line())
    }

    /**
     * A pose that stands still is not proof the motor was cut. This is the AO review's counter-example
     * made concrete: the modelled endpoint keeps reporting live motor output after the fault, so a run
     * whose published pose never moved can still have its motor signal running. Only the endpoint's own
     * post-interruption frame settles it, and an unmeasured endpoint settles nothing.
     */
    @Test
    fun `a still pose does not prove the motor was cut`() {
        fun interrupted(motor: P3Demos.MotorSample?, reads: Int? = 1) = Snapshot(
            result = "CANCELLED", detail = "FEEDBACK_STALE", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = 0.2, poseAfterM = 0.2,
            headingBeforeRad = 0.0, headingAtInterruptRad = 0.0, headingAfterRad = 0.0,
            bodyState = "STOPPED", source = "SOFTWARE_SIM",
            taskState = "LOST", taskDetail = "FEEDBACK_STALE", stopPhase = "ACKNOWLEDGED",
            runtimeCancelledMove = true, resultsAfterStopRequest = 1,
            stopCounterAdvancedAfterStop = true, goalsSentAfterStop = 0,
            completed = true, elapsedMs = 900, unfinishedReason = null,
            motorAtInterruptM = 0.2, motorAfterInterrupt = motor,
            stopGoalStatusReadsAfterRequest = reads,
        )
        // Output cut, pose still: the only combination that proves the fault was honoured.
        val cut = interrupted(P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", 0.2))
        assertEquals(Verdict.PASS, P3Demos.judgeStop(cut).verdict, P3Demos.judgeStop(cut).line())
        assertEquals(Verdict.PASS, P3Demos.judgeFeedbackLoss(cut).verdict, P3Demos.judgeFeedbackLoss(cut).line())
        // The endpoint still reports accepted, settling or running output while the pose stands still.
        for (live in listOf("ACCEPTED", "SETTLING", "RUNNING")) {
            val motor = P3Demos.MotorSample("RUNNING", live, 0.35)
            val running = interrupted(motor)
            val stop = P3Demos.judgeStop(running)
            val loss = P3Demos.judgeFeedbackLoss(running)
            assertEquals(Verdict.FAIL, stop.verdict, stop.line())
            assertEquals(Verdict.FAIL, loss.verdict, loss.line())
            assertTrue(stop.detail.contains("端点输出未切断"), stop.line())
            assertTrue(loss.detail.contains("端点输出未切断"), loss.line())
        }
        // No post-interruption frame at all: unmeasured is not evidence.
        val blank = interrupted(null)
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(blank).verdict, P3Demos.judgeStop(blank).line())
        assertEquals(Verdict.FAIL, P3Demos.judgeFeedbackLoss(blank).verdict, P3Demos.judgeFeedbackLoss(blank).line())
        // Demo 3 only: output cut, but the Runtime stopped reading the goal, so nobody would have seen
        // it keep running. The demo does not claim a confirmed cancel on evidence it never collected.
        val unwatched = interrupted(P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", 0.2), reads = 0)
        val unwatchedReport = P3Demos.judgeStop(unwatched)
        assertEquals(Verdict.FAIL, unwatchedReport.verdict, unwatchedReport.line())
        assertTrue(unwatchedReport.detail.contains("不再轮询"), unwatchedReport.line())
        // The endpoint's recorded travel disagrees between the request and the post-interrupt frame,
        // even though it declares the output cut: the motor had not actually got there.
        for (wrong in listOf(0.05, 0.35)) {
            val drifted = interrupted(P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", wrong))
            val driftedStop = P3Demos.judgeStop(drifted)
            val driftedLoss = P3Demos.judgeFeedbackLoss(drifted)
            assertEquals(Verdict.FAIL, driftedStop.verdict, driftedStop.line())
            assertEquals(Verdict.FAIL, driftedLoss.verdict, driftedLoss.line())
            assertTrue(driftedStop.detail.contains("行程未冻结"), driftedStop.line())
            assertTrue(driftedLoss.detail.contains("行程未冻结"), driftedLoss.line())
        }
        // A post-interrupt frame without any travel in it is unmeasured, not frozen.
        val noTravel = interrupted(P3Demos.MotorSample("RUNNING", "LEASE_LAPSED", null))
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(noTravel).verdict, P3Demos.judgeStop(noTravel).line())
    }

    /**
     * The travel half is a real criterion on the live channel, not a figure that can only ever pass.
     *
     * The endpoint freezes its travel the instant output is cut, so after a real STOP the post-interrupt
     * frame agrees with the pre-request sample (that is what makes the run pass), while a model that kept
     * integrating after the cut would be caught here — the fixture below is that model, and it must fail.
     * Probing also proves the frame is the endpoint's own: the rehearsal reads the model, it does not
     * write the verdict into it.
     */
    @Test
    fun `the post-interrupt travel is the model's own and has frozen there`() = runBlocking {
        val clock = { System.nanoTime() / 1_000_000 }
        val scope = CoroutineScope(Dispatchers.Default)
        val stopped = P3Demos.run(P3Demos.ALL[2], scope, clock)
        val before = assertNotNull(stopped.motorAtInterruptM, "the STOP run must be measured at the motor")
        val sample = assertNotNull(stopped.motorAfterInterrupt, "the endpoint must answer the probe")
        assertEquals("LEASE_LAPSED", sample.reason, "the modelled output must report itself cut")
        val after = assertNotNull(sample.travelM, "the probe frame must carry the model's travel")
        assertTrue(abs(abs(after) - abs(before)) <= P3Demos.HELD_TOLERANCE_M,
            "pre=$before post=$after: the model's travel must be frozen where the output was cut")
        assertTrue(stopped.motorTravelFrozenM, "the travel half must be satisfied on this channel")
        // The same run with a model that did not freeze: the criterion has to reject it.
        val drifting = stopped.copy(motorAfterInterrupt = sample.copy(travelM = abs(before) + 0.15))
        assertFalse(drifting.motorTravelFrozenM, "a travel that ran on past the cut is not frozen")
        assertEquals(Verdict.FAIL, P3Demos.judgeStop(drifting).verdict, P3Demos.judgeStop(drifting).line())
    }

    /**
     * The wrong implementation of demo 4: a link that stops answering is read as "the goal must be
     * done", and the run is reported as SUCCESS with the full distance. Kept in the test suite so the
     * judge is measured against a real broken alternative rather than only against its own happy path.
     */
    private fun feedbackLossUnderBrokenJudge(): P3Demos.Report {
        val broken = Snapshot(
            result = "SUCCESS", detail = "Silence on the link is treated as completion", simulated = true,
            poseBeforeM = 0.0, poseAtInterruptM = 0.3, poseAfterM = P3Demos.STOP_MISSION_M,
            headingBeforeRad = 0.0, headingAtInterruptRad = 0.0, headingAfterRad = 0.0,
            bodyState = "STOPPED", source = "SOFTWARE_SIM",
            taskState = "COMPLETED", taskDetail = "ENCODER_SETTLED", stopPhase = null,
            runtimeCancelledMove = false, resultsAfterStopRequest = 0,
            stopCounterAdvancedAfterStop = null, goalsSentAfterStop = 0,
            completed = true, elapsedMs = 12_000, unfinishedReason = null,
            // It kept driving past the cut and completed the distance: the fault was not honoured.
            motorAtInterruptM = 0.3,
            motorAfterInterrupt = P3Demos.MotorSample("COMPLETED", "ENCODER_SETTLED", 0.9),
        )
        return P3Demos.judgeFeedbackLoss(broken)
    }

    private fun TestScope.clockOf(): () -> Long = { testScheduler.currentTime }
}
