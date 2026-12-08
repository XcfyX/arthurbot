package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * STOP at each of the three moments a task can be in, and the difference between `cancel` and `stop`.
 *
 * "No late motion after STOP" is asserted the only way that means anything: a counted body whose motion
 * calls must not grow while the scheduler is pumped long past the moment of the STOP. A phase field that
 * reads CANCELLED proves the bookkeeping; the call count proves nothing reached the body.
 *
 * The three moments use real seams of the executor, not test-only hooks:
 * - **inference** — the turn is waiting for a proposal that arrives late;
 * - **queued** — the step finished, the announcement is on the wire, the next step is in the queue;
 * - **executing** — the body is driving the current step.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StopDuringTaskTest {

    @Test fun stopWhileInferenceIsPendingLeavesNoMotionAndCancelsTheTask() = runTest {
        val late = object : BrainProvider {
            override val name = "late"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult = withContext(NonCancellable) {
                delay(2_000)
                BrainResult("move", listOf(Skill.Move(0.3), Skill.Rotate(PI / 2)), confidence = 1.0)
            }
        }
        val rig = Rig(this, late)
        try {
            rig.runtime.submit("往前走一点点")!!
            runCurrent()
            assertTrue(rig.runtime.stop(reason = "UserStop"))
            // The late proposal still arrives; it must not reach the body.
            advanceTimeBy(5_000); runCurrent()
            assertEquals(0, rig.moves, "no motion may start after a STOP cancelled the pending inference")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM)
            assertEquals(ActionResult.CANCELLED, rig.runtime.world.value.task.lastActionResult)
            assertTrue(rig.runtime.world.value.safety.motionStopLatch, "STOP keeps its latch")
            assertNull(rig.runtime.taskProgress(), "nothing is live for a later STOP to report")
        } finally { rig.runtime.close() }
    }

    @Test fun stopWhileTheNextStepIsQueuedNeverStartsIt() = runTest {
        val gate = CompletableDeferred<Unit>()
        val rig = Rig(this, provider = null, voice = ParkedVoice(gate))
        try {
            rig.runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            // Step 1 finishes, then the step announcement parks on the voice: step 2 is queued, not started.
            runCurrent()
            advanceTimeBy(1_500); runCurrent()
            assertEquals(1, rig.moves, "only the first step may have reached the body")
            assertTrue(rig.steps().any { it == "step=1/3 move" }, rig.steps().toString())
            assertFalse(rig.steps().any { it?.startsWith("step=2/3") == true }, "step 2 must not have started yet: ${rig.steps()}")

            assertTrue(rig.runtime.stop(reason = "UserStop"))
            gate.complete(Unit)
            advanceTimeBy(10_000); runCurrent()

            assertEquals(1, rig.moves, "a queued step must never reach the body after STOP")
            assertEquals(0.0, rig.runtime.body.state.value.pose.headingRad, "the queued rotation never ran")
            assertFalse(rig.steps().any { it?.startsWith("step=2/3") == true }, "no step after the STOP may start: ${rig.steps()}")
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase)
            assertEquals(1, task.stepIndex, "the step that did finish stays counted")
            assertEquals(3, task.stepTotal)
            assertTrue(task.detail.orEmpty().startsWith("STOP_CANCELLED"), "detail=${task.detail}")
        } finally { rig.runtime.close() }
    }

    @Test fun stopWhileAStepIsExecutingCutsItAndNothingMovesAfterwards() = runTest {
        val rig = Rig(this, provider = null)
        try {
            rig.runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            advanceTimeBy(400); runCurrent()
            // The step really is driving: the body reports MOVING and the step is on the task axis.
            assertEquals(dev.mibot.core.state.BodyState.MOVING, rig.runtime.body.state.value.motionState)
            assertEquals(1, rig.runtime.world.value.task.stepId, "the step in flight is named on the task axis")

            assertTrue(rig.runtime.stop(reason = "UserStop"))
            // Pump the scheduler well past the remaining plan: the motion call count and the pose must be
            // exactly what the STOP left, not one step further.
            advanceTimeBy(20_000); runCurrent()
            assertEquals(1, rig.moves, "no step may start after the STOP")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM, "the cut move never completed, so it never committed a pose")
            assertEquals(0.0, rig.runtime.body.state.value.pose.headingRad, "no rotation may follow the STOP")
            assertEquals(dev.mibot.core.state.BodyState.STOPPED, rig.runtime.body.state.value.motionState)
            assertEquals(TaskPhase.CANCELLED, rig.runtime.world.value.task.phase)
            assertEquals(0, rig.runtime.world.value.task.stepIndex, "the cut step never completed")
            assertTrue(rig.runtime.world.value.safety.motionStopLatch)
            assertTrue(rig.journalEvents().any { it.event == "TaskCancelled" }, "the cancellation is observable in the journal")
        } finally { rig.runtime.close() }
    }

    @Test fun cancelDropsTheRestOfTheTaskWithoutTouchingTheStopLatch() = runTest {
        val gate = CompletableDeferred<Unit>()
        val rig = Rig(this, provider = null, voice = ParkedVoice(gate))
        try {
            rig.runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            runCurrent()
            advanceTimeBy(1_500); runCurrent()
            assertFalse(rig.runtime.world.value.safety.motionStopLatch, "nothing has latched yet")

            assertTrue(rig.runtime.cancelTask())
            gate.complete(Unit)
            advanceTimeBy(10_000); runCurrent()

            // The remaining work is abandoned on the task axis...
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase)
            assertEquals(1, task.stepIndex)
            assertEquals(1, rig.moves, "a cancelled task must not run its queued steps")
            assertEquals(0.0, rig.runtime.body.state.value.pose.headingRad)
            // ...but cancel is not an emergency: the latch alone did not change, so motion stays possible.
            assertFalse(rig.runtime.world.value.safety.motionStopLatch,
                "cancel must never produce or release a STOP latch on its own")
            assertFalse(rig.journalEvents().any { it.event == "UserStop" }, "cancel is not a STOP")

            // A new task is accepted straight away: cancel abandons work, it does not lock the robot.
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(2, rig.moves, "a task submitted after a cancel must run")
            assertEquals(TaskPhase.COMPLETED, rig.runtime.world.value.task.phase)
        } finally { rig.runtime.close() }
    }

    /**
     * The latch is only ever tested from the unlatched side above. In the latched state a cancel must
     * still be a cancel, not an implicit release: it keeps the latch, keeps motion refused, and only the
     * explicit resume may clear it.
     */
    @Test fun cancelWhileLatchedKeepsTheLatchAndOnlyExplicitResumeReleasesIt() = runTest {
        val rig = Rig(this, provider = null)
        try {
            assertTrue(rig.runtime.stop(reason = "UserStop"))
            assertTrue(rig.runtime.world.value.safety.motionStopLatch, "STOP latches")
            // A cancel while latched must not be an implicit STOP release.
            assertTrue(rig.runtime.cancelTask())
            assertTrue(rig.runtime.world.value.safety.motionStopLatch,
                "cancel must not release an existing STOP latch")
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(ActionResult.BLOCKED, rig.runtime.world.value.task.lastActionResult)
            assertEquals(0, rig.moves, "motion stays refused while latched")
            // The explicit resume is the only release, and then motion works again.
            assertTrue(rig.runtime.resumeMotion())
            assertFalse(rig.runtime.world.value.safety.motionStopLatch)
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(1, rig.moves, "only the explicit resume re-enables motion")
        } finally { rig.runtime.close() }
    }

    @Test fun stopStillRequiresAnExplicitResumeLikeBefore() = runTest {
        val rig = Rig(this, provider = null)
        try {
            rig.runtime.submit("前进 20 厘米")!!
            advanceTimeBy(300); runCurrent()
            assertTrue(rig.runtime.stop(reason = "UserStop"))
            advanceTimeBy(5_000); runCurrent()
            // The established STOP semantics are untouched by the task axis: motion needs an explicit resume.
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(ActionResult.BLOCKED, rig.runtime.world.value.task.lastActionResult)
            assertEquals(1, rig.moves, "a latched runtime must not accept new motion")
            assertTrue(rig.runtime.resumeMotion())
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(2, rig.moves, "an explicit resume is what re-enables motion")
        } finally { rig.runtime.close() }
    }

    /** A voice that parks the step announcement, which is the real seam between two steps. */
    private class ParkedVoice(private val gate: CompletableDeferred<Unit>) : SpeechOutputService {
        override suspend fun speak(text: String): Boolean { gate.await(); return false }
        override fun stop() {}
    }

    /** A counted body: the motion call count is what "no late motion" is measured on. */
    private class CountingBody(private val target: BodyService) : BodyService by target {
        var moves = 0
            private set
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves++
            return target.move(distanceM, speedMps)
        }
    }

    private class Rig(scope: TestScope, provider: BrainProvider?, voice: SpeechOutputService? = null) {
        private val clock = { scope.testScheduler.currentTime }
        private val counting = CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        val body: BodyService = counting
        val moves get() = counting.moves
        val runtime: RobotRuntime

        init {
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
            val router = if (provider == null) dev.mibot.core.brain.BrainRouter(dev.mibot.core.TextPlanBrain(), timeoutMs = 1_000)
                else dev.mibot.core.brain.BrainRouter(provider, timeoutMs = 1_000)
            runtime = RobotRuntime(scope.backgroundScope, world, body, router = router,
                voice = voice ?: dev.mibot.core.voice.SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }

        fun steps(): List<String?> = journalEvents().filter { it.event == "TaskStepStarted" }.map { it.state }
        fun journalEvents() = runtime.journal.events.value
    }
}
