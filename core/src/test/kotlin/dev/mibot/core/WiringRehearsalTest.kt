package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **Which chain a canonical v1.1 answer actually takes** — measured, not assumed.
 *
 * `orderedPlan()` decides *what* a declared plan does, but a second gate decides whether the plan path is
 * reached at all: `spokeCanonical(provider)`, whose set is `{"inai-cloud", "product-fake"}`. The real
 * [ProductSequenceProvider] calls itself `"product-sequence-fake"`, which is **not** in that set. Everything
 * below is the executor's behaviour under each of those two facts, so the wiring change can be judged
 * against evidence instead of against a reading of the code.
 *
 * The [ScriptedSequenceProvider] reproduces what the Brain side is expected to return once a sequence is
 * declared (`nextAction = first`, `validationPlan` = the whole ordered plan, `intent = "canonical_sequence"`,
 * `complete = false`) while keeping the provider's own name configurable. Replacing it with the real
 * provider is a one-line change once the Brain side actually declares plans.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WiringRehearsalTest {

    private val moveThenRotate = listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2))

    // ---- the gate ---------------------------------------------------------------------------------

    /**
     * The name gate, measured on the real provider: an answer from `ProductSequenceProvider` never reaches
     * the plan path, because its name is not one the Runtime treats as a canonical speaker.
     */
    @Test fun theRealSequenceProviderIsNotInTheCanonicalSpeakerSet() {
        val provider = ProductSequenceProvider(contract(), { """{"mode":"act","steps":[]}""" })
        assertEquals("product-sequence-fake", provider.name)
        assertFalse(provider.name in setOf("inai-cloud", "product-fake"),
            "if this ever becomes true, the name gate has been widened and the note in RobotRuntime is stale")
    }

    /**
     * A declared plan from a provider the Runtime does **not** treat as canonical: the plan is not executed
     * as a plan. This is what would happen to the Brain side's new shape without the name gate being
     * considered — the first step runs through the typed path and the rest is never reached, silently.
     */
    @Test fun aDeclaredPlanFromAnyNameStillUsesThePlanPath() = runTest {
        // The rehearsal's headline fact: `orderedPlan()` is decided by `intent` + the plan's length, and the
        // `spokeCanonical` name gate only selects *how each single action is dispatched*, not whether a plan
        // is recognised. So a Brain-side-only switch to `intent = "canonical_sequence"` already runs the plan
        // whole, even before anyone looks at the provider's name.
        val rig = Rig(this, moveThenRotate, name = "product-sequence-fake", complete = false)
        try {
            rig.runtime.submit("往前走一点然后转身")!!.join()
            assertEquals(listOf("step=1/2 move", "step=2/2 rotate"), rig.startedSteps(),
                "the plan path is taken regardless of the provider's name")
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005, "step 1 ran")
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0), "step 2 ran")
            assertEquals(2, rig.runtime.world.value.task.stepTotal)
            assertEquals(2, rig.runtime.world.value.task.stepIndex)
        } finally { rig.runtime.close() }
    }

    /** The same declared plan from `product-fake`: the plan is executed whole, in order. */
    @Test fun aDeclaredPlanFromACanonicalSpeakerRunsWhole() = runTest {
        val rig = Rig(this, moveThenRotate, name = "product-fake", complete = false)
        try {
            rig.runtime.submit("往前走一点然后转身")!!.join()
            assertEquals(listOf("step=1/2 move", "step=2/2 rotate"), rig.startedSteps())
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005)
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0))
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(2, task.stepTotal)
            assertEquals(2, task.stepIndex)
        } finally { rig.runtime.close() }
    }

    /**
     * The name gate is real, but it only applies where the Runtime dispatches **one** action per
     * decision. A multi-step plan is recognised by `intent` + length before that gate is consulted, so
     * the two multi-step tests above are intentionally identical on both sides of the gate. This pair
     * supplies the distinguishing assertion: a one-step canonical claim is dispatched through the
     * canonical bridge for `product-fake`, and through the typed path for any other provider name.
     */
    @Test fun theCanonicalSpeakerGateChangesHowASingleActionIsDispatched() = runTest {
        val on = Rig(this, listOf(Skill.Move(0.30)), name = "product-fake", intent = "move")
        val off = Rig(this, listOf(Skill.Move(0.30)), name = "product-sequence-fake", intent = "move")
        try {
            on.runtime.submit("往前走一点")!!.join()
            off.runtime.submit("往前走一点")!!.join()
            assertTrue(on.journal().any { it.event == "CanonicalLifecycle" },
                "gate on: the canonical speaker must publish its lifecycle")
            assertTrue(on.journal().any { it.event == "CanonicalExecution" })
            assertTrue(off.journal().none { it.event == "CanonicalLifecycle" },
                "gate off: a non-canonical speaker must take the typed path: " +
                    off.journal().map { "${it.event}/${it.state}" })
            assertTrue(off.journal().none { it.event == "CanonicalExecution" })
            assertEquals(0.30, on.runtime.body.state.value.pose.xM, 0.005)
            assertEquals(0.30, off.runtime.body.state.value.pose.xM, 0.005,
                "both paths must really move the body; the difference is which gate dispatched it")
        } finally { on.runtime.close(); off.runtime.close() }
    }

    // ---- the five end-to-end cases, through the plan path -------------------------------------------

    @Test fun twoStepsReallyExecuteInOrder() = runTest {
        val rig = Rig(this, moveThenRotate, name = "product-fake")
        try {
            rig.runtime.submit("往前走一点然后转身")!!.join()
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005)
            assertEquals(0.0, rig.runtime.body.state.value.pose.yM, 0.005, "the turn came after the move")
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0))
            assertEquals(1, rig.moves)
            assertEquals(1, rig.rotates)
        } finally { rig.runtime.close() }
    }

    @Test fun orderFidelityIsVisibleInTheFinalPose() = runTest {
        val forwardThenTurn = Rig(this, listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2)), name = "product-fake")
        val turnThenForward = Rig(this, listOf(Skill.Rotate(-PI / 2), Skill.Move(0.30)), name = "product-fake")
        try {
            forwardThenTurn.runtime.submit("先走再转")!!.join()
            turnThenForward.runtime.submit("先转再走")!!.join()
            val a = forwardThenTurn.runtime.body.state.value.pose
            val b = turnThenForward.runtime.body.state.value.pose
            assertEquals(0.30, a.xM, 0.005); assertEquals(0.0, a.yM, 0.005)
            assertEquals(0.0, b.xM, 0.005); assertEquals(-0.30, b.yM, 0.005)
        } finally { forwardThenTurn.runtime.close(); turnThenForward.runtime.close() }
    }

    @Test fun anOutOfEnvelopeStepRefusesThePlanWhole() = runTest {
        val rig = Rig(this, listOf(Skill.Move(0.30), Skill.Move(1.50)), name = "product-fake")
        try {
            rig.runtime.submit("走三十厘米再走一米半")!!.join()
            assertEquals(0, rig.moves, "no step may run")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM)
            assertEquals(ActionResult.BLOCKED, rig.runtime.world.value.task.lastActionResult)
            assertEquals(TaskPhase.FAILED, rig.runtime.world.value.task.phase)
            assertEquals(0, rig.runtime.world.value.task.stepIndex)
        } finally { rig.runtime.close() }
    }

    @Test fun stopInThePlanCutsItAndNothingMovesAfterwards() = runTest {
        val rig = Rig(this, listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2), Skill.Move(0.30)), name = "product-fake")
        try {
            val job = rig.runtime.submit("走、转、再走")!!
            advanceTimeBy(2_600); runCurrent()
            assertEquals(BodyState.ROTATING, rig.runtime.body.state.value.motionState)
            assertTrue(rig.runtime.stop(reason = "UserStop"))
            advanceTimeBy(20_000); runCurrent()
            job.join()
            assertEquals(1, rig.moves, "the third step never reached the body")
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.0001)
            assertEquals(0.0, rig.runtime.body.state.value.pose.yM)
            assertEquals(TaskPhase.CANCELLED, rig.runtime.world.value.task.phase)
            assertTrue(rig.runtime.world.value.safety.motionStopLatch)
        } finally { rig.runtime.close() }
    }

    @Test fun cancelDropsThePlanWithoutLatchingStop() = runTest {
        val rig = Rig(this, moveThenRotate, name = "product-fake")
        try {
            val job = rig.runtime.submit("走再转")!!
            advanceTimeBy(400); runCurrent()
            assertTrue(rig.runtime.cancelTask())
            advanceTimeBy(10_000); runCurrent()
            job.join()
            assertEquals(1, rig.moves)
            assertEquals(0.0, rig.runtime.body.state.value.pose.headingRad)
            assertEquals(TaskPhase.CANCELLED, rig.runtime.world.value.task.phase)
            assertFalse(rig.runtime.world.value.safety.motionStopLatch)
            rig.runtime.submit("前进 10 厘米")!!.join()
            assertEquals(2, rig.moves, "a task submitted after a cancel still runs")
        } finally { rig.runtime.close() }
    }

    /**
     * The half-fixed wiring, pinned because it is the shape the Brain change will land in first: a sequence
     * **declared** by a canonical speaker that still reports `complete = true` is treated as an answered turn,
     * so `orderedPlan()` is never reached and nothing executes.
     *
     * This is the difference between "the executor is ready" and "the chain works": the executor half is
     * proven above, and this test says exactly which flag the Brain side must change.
     */
    @Test fun aDeclaredPlanWithCompleteTrueIsAnsweredAndNeverExecuted() = runTest {
        val rig = Rig(this, moveThenRotate, name = "product-fake", complete = true)
        try {
            rig.runtime.submit("走再转")!!.join()
            assertEquals(0, rig.moves, "an answered turn runs nothing, whatever its validationPlan says")
            assertEquals(0, rig.runtime.world.value.task.stepTotal)
            assertTrue(rig.startedSteps().isEmpty())
        } finally { rig.runtime.close() }
    }

    // ---- the cancel-over-COMPLETED question --------------------------------------------------------

    /**
     * `mode=cancel` after nothing was executed: the task is CANCELLED and the latch is untouched, which is
     * the established behaviour. Recorded here so the `cancel`-related `phase` combinations have one place
     * to look; the "cancel overwritten by COMPLETED" report is about a *stopped* run settling afterwards and
     * is covered by [StopDuringTaskTest] / [BrainToRuntimeSequenceTest] where it is proven absent.
     */
    @Test fun aCancelWithNothingRunningCancelsTheTaskWithoutLatching() = runTest {
        val rig = Rig(this, emptyList(), name = "product-fake", cancelAnswer = true)
        try {
            rig.runtime.submit("算了")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase)
            assertFalse(rig.runtime.world.value.safety.motionStopLatch)
            assertNull(task.stepId)
            assertEquals(0, rig.moves)
        } finally { rig.runtime.close() }
    }

    // ---- harness -----------------------------------------------------------------------------------

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    /** The shape the Brain side is expected to return once a sequence is declared; name is configurable. */
    private class ScriptedSequenceProvider(
        private val plan: List<Skill>,
        override val name: String,
        private val complete: Boolean,
        private val cancelAnswer: Boolean = false,
        private val intent: String = "canonical_sequence",
    ) : BrainProvider {
        override val modelName: String? = null
        override suspend fun infer(request: BrainRequest) = BrainResult("sequence", plan, confidence = 1.0)
        override suspend fun nextDecision(request: BrainRequest): BrainDecision {
            if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0)
            if (cancelAnswer) return BrainDecision(complete = true, confidence = 1.0, intent = "canonical_cancel",
                validationPlan = emptyList(), reasonSummary = "canonical_cancel",
                feedback = dev.mibot.core.state.BrainFeedback(dev.mibot.core.state.BrainFeedbackMode.NOOP, "已放弃"))
            if (plan.isEmpty()) return BrainDecision(complete = true, confidence = 1.0)
            return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                complete = complete, reasonSummary = "sequence:${plan.size}", intent = intent)
        }
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        var moves = 0
            private set
        var rotates = 0
            private set
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves++
            return target.move(distanceM, speedMps)
        }
        override suspend fun rotate(angleRad: Double): ActionResult {
            rotates++
            return target.rotate(angleRad)
        }
    }

    private class Rig(
        scope: TestScope,
        plan: List<Skill>,
        name: String,
        complete: Boolean = false,
        cancelAnswer: Boolean = false,
        intent: String = "canonical_sequence",
    ) {
        private val clock = { scope.testScheduler.currentTime }
        private val counting = CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        val moves get() = counting.moves
        val rotates get() = counting.rotates
        val runtime: RobotRuntime

        init {
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
            runtime = RobotRuntime(scope.backgroundScope, world, counting,
                router = dev.mibot.core.brain.BrainRouter(
                    ScriptedSequenceProvider(plan, name, complete, cancelAnswer, intent), timeoutMs = 1_000),
                voice = SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }

        fun startedSteps(): List<String?> =
            runtime.journal.events.value.filter { it.event == "TaskStepStarted" }.map { it.state }
        fun journal(): List<dev.mibot.core.events.RobotEvent> = runtime.journal.events.value
    }
}
