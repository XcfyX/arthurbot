package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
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
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The boundary between the two decision shapes a producer can declare, as the Runtime resolves it.
 *
 * `orderedPlan()` only takes over when the producer declares **more than one** step. A canonical
 * producer that declares a one-step plan as a sequence therefore falls through to the canonical single
 * action path. The older version of this test used a non-canonical fixture name, so it actually
 * exercised the legacy typed path and asserted the old `stepTotal = 0` bookkeeping. This fixture now
 * names itself as the canonical producer (`product-fake`) and pins the current single-step contract:
 * one accepted canonical action is queued as step 1 of 1, without multi-step sequence wording.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SingleStepSequenceTest {

    /**
     * **G-Brain Step 4:** a producer that declares a one-step plan is now executed through the sequence
     * queue like any other declared plan — the action runs, `stepTotal = 1`, and exactly one step is
     * announced. The old difference ("a one-step sequence keeps `stepTotal = 0` while the typed path does
     * not") is exactly what "single and multi share one pipeline" removes; the wording still stays
     * single-action (no `AI_SEQUENCE`), because one step is not a sequence to the user.
     */
    @Test fun aOneStepSequenceRunsAndIsCountedAsOneStep() = runTest {
        val rig = Rig(this, listOf(Skill.Move(0.20)), "canonical_sequence")
        try {
            rig.runtime.submit("往前走一点点")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(1, task.stepTotal, "a declared one-step plan is one numbered step")
            assertEquals(1, task.stepIndex)
            assertNull(task.stepId, "nothing is in flight once it settled")
            assertEquals(1, rig.runtime.journal.events.value.count { it.event == "TaskStepStarted" },
                "the one step is announced once: ${rig.runtime.journal.events.value.map { it.event }.distinct()}")
            // The user-visible line must not claim a multi-step sequence existed.
            assertTrue(!task.detail.orEmpty().contains("AI_SEQUENCE"),
                "a one-step task must not use the sequence wording: ${task.detail}")
            assertEquals(0.20, rig.runtime.body.state.value.pose.xM, 0.005, "the step really ran")
        } finally { rig.runtime.close() }
    }

    /**
     * Two steps with the identical actions are visibly a sequence: the numbered progress line and the step
     * counters say so. This is the control for the test above — the difference comes from the plan's length,
     * not from the declaration being ignored.
     */
    @Test fun aTwoStepSequenceIsReportedAsNumberedProgress() = runTest {
        val rig = Rig(this, listOf(Skill.Move(0.10), Skill.Move(0.10)), "canonical_sequence")
        try {
            rig.runtime.submit("往前挪两次")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(2, task.stepTotal)
            assertEquals(2, task.stepIndex)
            assertEquals("AI_SEQUENCE completed 2/2", task.detail)
            assertEquals(0.20, rig.runtime.body.state.value.pose.xM, 0.005)
        } finally { rig.runtime.close() }
    }

    /**
     * A one-step declaration that also carries a feedback answer is still just an answered request: the
     * sequence claim alone never makes the Runtime treat it as a plan.
     */
    @Test fun aSequenceClaimWithNoActionLeavesTheTaskAnsweredNotExecuted() = runTest {
        val rig = Rig(this, listOf(Skill.Move(0.20)), "canonical_sequence", feedbackOnly = true)
        try {
            rig.runtime.submit("往前走一点点")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase, "an answered request is not a failure")
            assertEquals(0, task.stepTotal, "nothing was queued, so no step exists")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM, "no motion for a feedback-only answer")
        } finally { rig.runtime.close() }
    }

    private class Rig(
        scope: TestScope,
        plan: List<Skill>,
        intent: String,
        feedbackOnly: Boolean = false,
    ) {
        private val clock = { scope.testScheduler.currentTime }
        private val counting = CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        val runtime: RobotRuntime

        init {
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
            val provider = object : BrainProvider {
                // The Runtime's canonical single-action path is selected by this producer identity.
                override val name = "product-fake"
                override val modelName: String? = null
                override suspend fun infer(request: BrainRequest) = BrainResult("sequence", plan, confidence = 1.0)
                override suspend fun nextDecision(request: BrainRequest): BrainDecision {
                    if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0)
                    if (feedbackOnly) {
                        // The shape a provider uses for reply/clarify: a terminal answer, no action at all.
                        return BrainDecision(complete = true, confidence = 1.0, validationPlan = emptyList(),
                            reasonSummary = "canonical_feedback", intent = "canonical_reply",
                            feedback = dev.mibot.core.state.BrainFeedback(dev.mibot.core.state.BrainFeedbackMode.REPLY, "好的"))
                    }
                    return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                        reasonSummary = "sequence:${plan.size}", intent = intent)
                }
            }
            runtime = RobotRuntime(scope.backgroundScope, world, counting,
                router = dev.mibot.core.brain.BrainRouter(provider, timeoutMs = 1_000),
                voice = SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult = target.move(distanceM, speedMps)
    }
}
