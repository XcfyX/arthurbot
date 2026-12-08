package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.CanonicalSequenceJson
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BrainFeedbackMode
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
 * The **Brain → Runtime → body** chain for a canonical v1.1 answer: the protocol layer resolves one model
 * answer into one ordered plan, and the Runtime executes *that plan* — in order, whole or not at all.
 *
 * Two halves are pinned here because they fail independently:
 *
 * 1. **Planning** — what the real [ProductSequenceProvider] hands the executor for a fixed v1.1 payload.
 *    On today's main a sequence is still refused at that seam on purpose (`sequence_not_executable`,
 *    `#180`), so that test asserts the *current* contract and is marked for the switch to execution.
 * 2. **Execution** — what the Runtime does with the plan a producer declares. That half already holds
 *    today and is asserted unconditionally, including order fidelity, the per-turn budget, a mid-plan
 *    STOP, the whole-plan refusal and `cancel` versus `stop`.
 *
 * No model, device or port is involved: the transport is a fixed string and the body is the software mock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrainToRuntimeSequenceTest {

    private val moveThenRotate = """{"mode":"act","steps":[""" +
        """{"skill":"move_forward","args":{"distance_cm":30}},""" +
        """{"skill":"rotate","args":{"angle_deg":90}}]}"""
    private val rotateThenMove = """{"mode":"act","steps":[""" +
        """{"skill":"rotate","args":{"angle_deg":90}},""" +
        """{"skill":"move_forward","args":{"distance_cm":30}}]}"""

    // ---- 1. planning half: the real v1.1 provider ------------------------------------------------

    @Test fun theRealProviderResolvesFixedV11PayloadsIntoOrderedPlans() {
        // The resolution is the provider's own input to the executor, so this is the Brain-side half of the
        // chain: a fixed payload becomes one ordered plan, and a refusal becomes a refusal, never a prefix.
        val moveThenRotatePlan = CanonicalSequenceContract.V11.resolve(moveThenRotate, simulated())
        assertTrue(moveThenRotatePlan is CanonicalSequenceContract.Resolution.Plan, "$moveThenRotatePlan")
        assertEquals(listOf(Skill.Move(0.30, .15), Skill.Rotate(-PI / 2)), moveThenRotatePlan.steps,
            "the plan keeps the payload's own order and sign convention")

        // Out of envelope in one step refuses the whole answer rather than returning its valid prefix.
        val refused = CanonicalSequenceContract.V11.resolve(
            """{"mode":"act","steps":[{"skill":"move_forward","args":{"distance_cm":30}},""" +
                """{"skill":"move_forward","args":{"distance_cm":150}}]}""", simulated())
        assertTrue(refused is CanonicalSequenceContract.Resolution.Refused, "$refused")

        // A stop anywhere truncates to stop alone: nothing may be queued behind an emergency stop.
        val stopped = CanonicalSequenceContract.V11.resolve(
            """{"mode":"act","steps":[{"skill":"move_forward","args":{"distance_cm":30}},""" +
                """{"skill":"stop","args":{}},{"skill":"rotate","args":{"angle_deg":90}}]}""", simulated())
        assertEquals(listOf(Skill.Stop), (stopped as CanonicalSequenceContract.Resolution.Plan).steps)
    }

    /**
     * **The invariant that survives the wiring change**: a multi-step answer is never trimmed to its first
     * step. Both halves are pinned separately and absolutely, because an "either refusal or declaration is
     * fine" test passes no matter which one production takes — including a retirement of the claim path.
     *
     *  - the production default (v1-only contract) refuses the payload: no action, empty plan, `REJECTED`;
     *  - with v1.1 enabled the same payload is handed over whole, in order, as a declared plan.
     */
    @Test fun theSingleActionSurfaceNeverTruncatesASequenceToItsFirstStep() = runTest {
        val refused = ProductSequenceProvider(contract(), { moveThenRotate })
            .nextDecision(BrainRequest("先走三十厘米再右转九十度", simulated(), emptyList()))
        assertNull(refused.nextAction, "a refused sequence must hand over no action at all")
        assertTrue(refused.validationPlan.isEmpty(), "a refusal hands over no plan at all")
        assertEquals(BrainFeedbackMode.REJECTED, refused.feedback!!.mode,
            "a refusal is reported to the caller, not silently dropped")
        assertTrue(refused.feedback!!.text.contains("V11_DISABLED"), refused.feedback!!.text)

        val wholePlan = listOf(Skill.Move(0.30, .15), Skill.Rotate(-PI / 2))
        val declared = ProductSequenceProvider(contract(), { moveThenRotate }, sequences = CanonicalSequenceContract.V11)
            .nextDecision(BrainRequest("先走三十厘米再右转九十度", simulated(), emptyList()))
        assertEquals(wholePlan, declared.validationPlan,
            "a handed-over sequence must carry every step, not just the one it names as nextAction")
        assertEquals("canonical_sequence", declared.intent,
            "and declares itself a plan, which is what the Runtime executes as one task")
        assertEquals(wholePlan.first(), declared.nextAction)
        assertFalse(declared.complete, "complete=true would skip the ordered plan entirely")
    }

    // ---- 2. execution half: the Runtime runs the plan it is given --------------------------------

    @Test fun anOrderedPlanMovesAndTurnsToThePoseTheOrderImplies() = runTest {
        val rig = Rig(this, plan = listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2)))
        try {
            rig.runtime.submit("往前挪三十厘米，然后再向右转九十度")!!.join()
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005, "step 1 moved 30 cm forward")
            assertEquals(0.0, rig.runtime.body.state.value.pose.yM, 0.005, "the turn came after the move")
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0), "step 2 turned right 90°")
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(2, task.stepTotal)
            assertEquals(2, task.stepIndex)
        } finally { rig.runtime.close() }
    }

    @Test fun thePlanIsExecutedInItsOwnOrderAndNeverReordered() = runTest {
        // The same two actions in the other order must leave the robot somewhere else entirely: a move after
        // a right turn goes along -y, not +x. A reordering executor would produce the other pose.
        val rig = Rig(this, plan = listOf(Skill.Rotate(-PI / 2), Skill.Move(0.30)))
        try {
            rig.runtime.submit("先向右转九十度，然后再往前挪三十厘米")!!.join()
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM, 0.005, "nothing travels along +x")
            assertEquals(-0.30, rig.runtime.body.state.value.pose.yM, 0.005, "the move follows the new heading")
            assertEquals(listOf("step=1/2 rotate", "step=2/2 move"), rig.startedSteps(),
                "the steps run in the plan's order, not in a normalised one")
        } finally { rig.runtime.close() }
    }

    /**
     * The three-step residual: a plan of move → turn → move must run **all three** steps, not just its
     * first. The old multi-step tests either stopped mid-plan or used a shorter plan, so a regression
     * that completed after the first move could still look green. Every step is checked on the body's
     * own motion count and on the resulting pose, which a single-step execution cannot fake.
     */
    @Test fun aThreeStepPlanCompletesEveryStepNotJustTheFirst() = runTest {
        val rig = Rig(this, plan = listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2), Skill.Move(0.30)))
        try {
            rig.runtime.submit("往前挪三十厘米，再向右转九十度，再往前挪三十厘米")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(3, task.stepTotal, "the whole plan is the task, not just its first step")
            assertEquals(3, task.stepIndex, "all three steps ran")
            assertEquals(listOf("step=1/3 move", "step=2/3 rotate", "step=3/3 move"), rig.startedSteps())
            // Two body moves, separated by the turn: a first-step-only executor would report one move
            // and leave the robot at +0.30/0.00 with heading 0.
            assertEquals(2, rig.moves, "both moves must reach the body")
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005, "first move ran once")
            assertEquals(-0.30, rig.runtime.body.state.value.pose.yM, 0.005,
                "the third move ran after the right turn, so it travels along -y")
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0))
            assertEquals(ActionResult.SUCCESS, task.lastActionResult)
        } finally { rig.runtime.close() }
    }

    @Test fun stopInTheMiddleOfTheSecondStepStopsTheWholePlanForGood() = runTest {
        val rig = Rig(this, plan = listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2), Skill.Move(0.30)))
        try {
            val job = rig.runtime.submit("往前走一点，转身，再往前走一点")!!
            // Step 1 completes, step 2 is driving: the STOP lands in the second step of the plan.
            advanceTimeBy(2_600); runCurrent()
            assertEquals(listOf("step=1/3 move", "step=2/3 rotate"), rig.startedSteps().take(2))
            assertEquals(dev.mibot.core.state.BodyState.ROTATING, rig.runtime.body.state.value.motionState)

            assertTrue(rig.runtime.stop(reason = "UserStop"))
            // Pump far past the rest of the plan: nothing may start or move afterwards.
            advanceTimeBy(20_000); runCurrent()
            job.join()
            assertEquals(1, rig.moves, "the third step must never reach the body")
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.0001, "the completed step is what remains")
            assertEquals(0.0, rig.runtime.body.state.value.pose.yM, "the cut turn committed nothing")
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase)
            assertEquals(1, task.stepIndex, "one step of three completed")
            assertEquals(3, task.stepTotal)
            assertTrue(rig.runtime.world.value.safety.motionStopLatch)
        } finally { rig.runtime.close() }
    }

    /**
     * The all-or-nothing rule through the Brain path: one step out of envelope refuses the plan, so the
     * valid first step never reaches the body.
     *
     * The task axis is part of the contract here, not bookkeeping: a refused request that settles
     * `COMPLETED` makes the interface show **已完成** for something the Runtime explicitly refused. That was
     * a real defect (the refusal returned without marking the run failed, and a run that accepted no step
     * looked like "nothing to do"); it is fixed now, and this assertion is what keeps it from returning.
     */
    @Test fun oneOutOfEnvelopeStepRefusesTheWholePlanSoTheFirstStepNeverRuns() = runTest {
        // 1.50 m is inside the plan-expansion budget but outside the Runtime's 100 cm motion envelope, and it
        // is the *second* step: a "run until something fails" executor would have moved 30 cm first.
        val rig = Rig(this, plan = listOf(Skill.Move(0.30), Skill.Move(1.50)))
        try {
            rig.runtime.submit("往前挪三十厘米，再往前挪一米半")!!.join()
            assertEquals(0, rig.moves, "the valid first step must not run when a later step is refused")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM)
            assertEquals(ActionResult.BLOCKED, rig.runtime.world.value.task.lastActionResult)
            assertEquals(0, rig.runtime.world.value.task.stepIndex, "no step of a refused plan is counted")
            assertEquals(dev.mibot.core.state.BodyState.STOPPED, rig.runtime.body.state.value.motionState)
            assertEquals(TaskPhase.FAILED, rig.runtime.world.value.task.phase,
                "a refused plan is FAILED, never COMPLETED: the interface must not show a refusal as 已完成")
            assertTrue(rig.runtime.journal.events.value.any { it.event == "TaskFailed" },
                "the refusal is observable in the journal")
        } finally { rig.runtime.close() }
    }

    @Test fun aStopInTheDeclaredPlanEndsTheTaskCancelledNotCompleted() = runTest {
        val plan = listOf(Skill.Move(.1), Skill.Stop)
        val rig = Rig(this, plan)
        rig.runtime.submit("执行测试序列")!!.join()
        val task = rig.runtime.world.value.task
        assertEquals(TaskPhase.CANCELLED, task.phase, "a stop must not be settled as a completed task")
        assertEquals(0, rig.moves, "nothing may execute before the stop")
        assertTrue(rig.runtime.world.value.safety.motionStopLatch, "the STOP authority still runs")
    }

    @Test fun aCancelDropsTheRestOfThePlanAndLeavesTheStopLatchAlone() = runTest {
        val rig = Rig(this, plan = listOf(Skill.Move(0.30), Skill.Rotate(-PI / 2)))
        try {
            val job = rig.runtime.submit("往前走一点，转身")!!
            advanceTimeBy(400); runCurrent()
            assertTrue(rig.runtime.cancelTask())
            advanceTimeBy(10_000); runCurrent()
            job.join()

            assertEquals(1, rig.moves, "the cancelled plan must not continue")
            assertEquals(0.0, rig.runtime.body.state.value.pose.headingRad, "the queued turn never ran")
            assertEquals(TaskPhase.CANCELLED, rig.runtime.world.value.task.phase)
            assertFalse(rig.runtime.world.value.safety.motionStopLatch,
                "cancel abandons work; it is not an emergency and never latches STOP")

            // Nothing is locked: the next plan is accepted straight away.
            rig.runtime.submit("往前挪十厘米")!!.join()
            assertEquals(2, rig.moves)
            assertEquals(TaskPhase.COMPLETED, rig.runtime.world.value.task.phase)
        } finally { rig.runtime.close() }
    }

    /**
     * The per-turn budget against the v1.1 step bound — the question review could not answer from reading:
     * a six-step answer is the largest the protocol can carry and must not be truncated by the turn budget.
     */
    @Test fun aSixStepPlanRunsCompletelyUnderThePerTurnBudget() = runTest {
        // The protocol's grammar bound is what a producer may declare; the executor's per-turn budget must
        // be at least that, or a legal six-step answer would be silently cut short.
        assertTrue(6 == CanonicalSequenceJson.MAX_STEPS, "the protocol bound is six steps")
        val rig = Rig(this, plan = List(6) { Skill.Wait(10) })
        try {
            rig.runtime.submit("等一会儿再等一会儿")!!.join()
            val task = rig.runtime.world.value.task
            assertEquals(6, task.stepTotal)
            assertEquals(6, task.stepIndex, "all six steps run: the per-turn budget (8) is above the protocol bound (6)")
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(6, rig.startedSteps().size, "each of the six steps was announced exactly once")
        } finally { rig.runtime.close() }
    }

    @Test fun thePlanExpansionRefusesAnythingLongerThanThePerTurnBudget() = runTest {
        // Nine steps exceed the executor's per-turn budget: expansion refuses the plan outright instead of
        // running a prefix, and the refusal is the expansion layer's own, before any body is touched.
        val budget = dev.mibot.core.behavior.TaskPlan.MAX_STEPS
        assertEquals(8, budget, "the per-turn budget is eight steps")
        val nine = List(budget + 1) { Skill.Wait(10) }
        assertTrue(runCatching { dev.mibot.core.behavior.TaskPlan.of(nine) }.exceptionOrNull() is IllegalArgumentException,
            "a nine-step plan must be refused instead of truncated")
        val ok = dev.mibot.core.behavior.TaskPlan.of(nine.dropLast(1))
        assertEquals(budget, ok.size, "every step inside the budget is kept")
    }

    // ---- harness ---------------------------------------------------------------------------------

    private fun simulated() = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    /** The producer the Runtime consumes: one declared ordered plan, then completion. */
    private class PlanBrain(private val plan: List<Skill>) : BrainProvider {
        override val name = "sequence-fixture"
        override val modelName: String? = null
        override suspend fun infer(request: BrainRequest): BrainResult = BrainResult("sequence", plan, confidence = 1.0)
        override suspend fun nextDecision(request: BrainRequest): BrainDecision {
            if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "goal_complete")
            // The same decision a v1.1 producer makes for an ordered answer. A producer declares the plan as
            // its whole `validationPlan`; it never narrows it to what it happens to think is valid, because
            // the Runtime's own whole-plan validation is what decides, and it must see every step.
            return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
        }
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        var moves = 0
            private set
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves++
            return target.move(distanceM, speedMps)
        }
    }

    private class Rig(scope: TestScope, plan: List<Skill>) {
        private val clock = { scope.testScheduler.currentTime }
        private val counting = CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        val moves get() = counting.moves
        val runtime: RobotRuntime

        init {
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
            runtime = RobotRuntime(scope.backgroundScope, world, counting,
                router = dev.mibot.core.brain.BrainRouter(PlanBrain(plan), timeoutMs = 1_000),
                voice = SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }

        fun startedSteps(): List<String?> =
            runtime.journal.events.value.filter { it.event == "TaskStepStarted" }.map { it.state }
    }
}
