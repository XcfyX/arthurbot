package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.behavior.TaskPlan
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The task axis and the plan-expansion layer: an ordered plan becomes numbered steps, each step's start
 * and outcome are observable on `WorldState.task` and in the journal, and the phase is its own axis
 * independent of the system, interaction and body states.
 *
 * Only what is new here is asserted; ordering, failure-abort and mid-sequence STOP already have coverage
 * in [MotionSequenceTest], so this file tests the *task lifecycle*, not the motion again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskExecutionTest {

    @Test fun planExpansionNumbersStepsAndAStopTruncatesEverythingAfterIt() {
        val move = Skill.Move(0.3)
        val rotate = Skill.Rotate(-Math.PI / 2)
        val plain = TaskPlan.of(listOf(move, rotate, move))
        assertEquals(listOf(1, 2, 3), plain.steps.map { it.stepId }, "steps are numbered 1..n in the submitted order")
        assertEquals(false, plain.single, "a three-step plan is never reported as a single command")
        assertEquals(rotate, plain.steps[1].skill, "the order of the actions is the plan")
        assertTrue(TaskPlan.of(listOf(move)).single, "one action keeps the single-command wording")

        // A stop anywhere in the plan ends it: the actions after an emergency stop must never be queued.
        val stopped = TaskPlan.of(listOf(move, Skill.Stop, rotate))
        assertEquals(listOf(Skill.Stop), stopped.steps.map { it.skill }, "a plan containing stop keeps STOP alone")
        assertEquals(1, stopped.size, "nothing may be queued behind an emergency stop")

        // The v1.1 grammar bound is the decoder's own, and the Runtime never expands more than it allows.
        assertEquals(dev.mibot.core.brain.CanonicalSequenceJson.MAX_STEPS, TaskPlan.CANONICAL_MAX_STEPS)
        assertEquals(6, TaskPlan.CANONICAL_MAX_STEPS)
        assertFailsWith<IllegalArgumentException>("a seventh v1.1 step is a protocol refusal, not a truncation") {
            TaskPlan.ofCanonical(List(7) { move })
        }
        assertEquals(6, TaskPlan.ofCanonical(List(6) { move }).size, "six steps are the v1.1 maximum")
    }

    @Test fun aRuleStopPlanClosesItsOwnTaskRunAsCancelled() = runTest {
        val runtime = runtime()
        try {
            runtime.submit("停止")!!.join()
            val task = runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase,
                "the rule STOP plan runs through runPlan and must end its TaskRun")
            assertEquals(ActionResult.CANCELLED, task.lastActionResult)
            assertTrue(runtime.world.value.safety.motionStopLatch)
        } finally {
            runtime.close()
        }
    }

    @Test fun aSequencePublishesPhaseAndStepProgressForEveryStep() = runTest {
        val runtime = runtime()
        try {
            val job = runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            runCurrent()
            // The task axis is RUNNING and names the step in flight, while the single-command path keeps its
            // own wording. This is the field an upper layer reads instead of parsing a detail string.
            assertEquals(TaskPhase.RUNNING, runtime.world.value.task.phase)
            assertEquals(3, runtime.world.value.task.stepTotal)
            assertEquals(1, runtime.world.value.task.stepId)
            job.join()

            val task = runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase, "a task whose every step succeeded is COMPLETED")
            assertEquals(3, task.stepIndex, "every accepted step ran")
            assertEquals(3, task.stepTotal)
            assertNull(task.stepId, "no step is in flight once the task settled")
            assertEquals(ActionResult.SUCCESS, task.lastActionResult)
            assertEquals(listOf("step=1/3 move", "step=2/3 rotate", "step=3/3 move"), startedSteps(runtime),
                "each step is announced once, in order, with its own id")
            assertTrue(runtime.journal.events.value.any { it.event == "TaskCompleted" }, "the task's own end is logged")
        } finally { runtime.close() }
    }

    @Test fun aSingleCommandStillReportsOneStepInsteadOfASequence() = runTest {
        val runtime = runtime()
        try {
            runtime.submit("前进 20 厘米")!!.join()
            val task = runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(1, task.stepTotal)
            assertEquals(1, task.stepIndex)
            // One action is still not a "sequence": the existing wording of the single path is untouched.
            assertTrue(!task.detail.orEmpty().startsWith("AI_SEQUENCE"), "detail=${task.detail}")
            assertEquals(listOf("step=1/1 move"), startedSteps(runtime))
        } finally { runtime.close() }
    }

    @Test fun theTaskAxisIsIndependentOfTheOtherStates() = runTest {
        val runtime = runtime()
        try {
            runtime.submit("前进 20 厘米，右转 90 度")!!.join()
            // The task finished; the system is still READY, the interaction went back to IDLE and the body
            // is stopped. None of those is derived from the task phase, or the other way round.
            assertEquals(TaskPhase.COMPLETED, runtime.world.value.task.phase)
            assertEquals(SystemState.READY, runtime.world.value.system.runtimeState)
            assertEquals(dev.mibot.core.state.InteractionState.IDLE, runtime.world.value.interaction.interactionState)
            assertEquals(dev.mibot.core.state.BodyState.STOPPED, runtime.body.state.value.motionState)
            // And a later task overwrites the phase without touching the system state.
            runtime.submit("前进 10 厘米")!!.join()
            assertEquals(TaskPhase.COMPLETED, runtime.world.value.task.phase)
            assertEquals(SystemState.READY, runtime.world.value.system.runtimeState)
        } finally { runtime.close() }
    }

    /**
     * canonical v1.1 end to end: one answer carries the whole ordered plan and **every** step runs.
     *
     * This is the regression the QA pass found: a v1.1 answer used to arrive as `nextAction = first step`
     * with `validationPlan` merely pre-validated, so "前进 30 再右转 90" moved 30 cm and reported complete.
     * The assertions below are the ones that catch a partial execution, not the shape of a field: the body's
     * own motion count, both pose components, the step counter advancing 1→2, and the task settling COMPLETED
     * with `stepTotal = 2`.
     *
     * The answer is handed to the Runtime as the [dev.mibot.core.brain.BrainDecision] a v1.1 producer makes
     * from it — the provider declaration the Runtime consumes — rather than through
     * `ProductSequenceProvider.nextDecision`, which on this main still refuses a sequence on purpose (see
     * `sequence_not_executable`). The planning half is pinned by [BrainToRuntimeSequenceTest]; this half is
     * the executor's, and it must keep holding once the producer starts declaring plans.
     */
    @Test fun aCanonicalOrderedPlanRunsEveryStepInsteadOfOnlyTheFirst() = runTest {
        val plan = listOf(Skill.Move(0.30), Skill.Rotate(-Math.PI / 2))
        val counting = CountingBody(MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true))
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val runtime = runtime(sequenceBrain(plan, calls), counting)
        try {
            // Every published task state while the turn runs, so the progress is observed as it happens
            // instead of reconstructed from whatever the final state happens to be.
            val seen = mutableListOf<dev.mibot.core.state.TaskInfo>()
            val collector = backgroundScope.launch { runtime.world.state.collect { seen += it.task } }
            // Deliberately outside the deterministic motion grammar, so this really is the Brain path: a
            // rule match would execute the same two skills and hide a broken executor behind a pass.
            runtime.submit("往前挪三十厘米，然后再向右转九十度")!!.join()
            runCurrent()
            collector.cancel()

            // The first call is the plan proposal; any further call would be this turn asking again, which a
            // one-shot ordered plan must not do (its completion is already known).
            assertEquals(1, calls.get(), "one proposal: the whole plan is proposed once, then executed")
            assertEquals(1, counting.moves, "the ordered plan has one motion step (the move), so one move call")
            assertEquals(1, counting.rotates, "the second step must run: a single-step execution would rotate zero times")
            assertEquals(0.30, runtime.body.state.value.pose.xM, 0.005, "step 1 moved 30 cm")
            assertEquals(-Math.PI / 2, runtime.body.state.value.pose.headingRad, Math.toRadians(1.0), "step 2 turned right 90°")
            assertTrue(seen.any { it.stepTotal == 2 && it.stepId == 1 },
                "the task must publish step 1 of 2 while it runs: ${seen.map { it.stepId }}")
            assertTrue(seen.any { it.stepTotal == 2 && it.stepId == 2 },
                "the task must reach step 2 of 2: ${seen.map { it.stepId }}")

            val task = runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(2, task.stepTotal, "the whole plan is the task, not just its first step")
            assertEquals(2, task.stepIndex, "both steps of the ordered plan ran")
            assertEquals(listOf("step=1/2 move", "step=2/2 rotate"), startedSteps(runtime),
                "steps run in the answer's own order")
        } finally { runtime.close() }
    }

    /**
     * The all-or-nothing half of the same contract: one invalid step refuses the plan, so the first step
     * never runs. Only the first plan element is out of envelope here, which is exactly the case where a
     * "run until something fails" executor would have moved the robot 30 cm before reporting.
     */
    @Test fun aPlanWithOneInvalidStepIsRefusedWholeAndNeverPartiallyExecuted() = runTest {
        // 200 cm is inside the protocol's shape but outside the Runtime's 100 cm motion envelope: the second
        // entry of [sequenceBrain]'s plan is the one that could not run, and the first must not run either.
        val plan = listOf(Skill.Move(0.30), Skill.Move(2.00))
        val counting = CountingBody(MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true))
        val runtime = runtime(sequenceBrain(plan), counting)
        try {
            // Again outside the rule grammar ("挪" is not a motion verb the rule engine knows), so the plan
            // really reaches the Brain path and is refused there, rather than being rejected by a rule.
            runtime.submit("往前挪两米，然后再向右转九十度")!!.join()
            assertEquals(0, counting.moves, "no step may run when the plan is refused")
            assertEquals(0, counting.rotates)
            assertEquals(0.0, runtime.body.state.value.pose.xM)
            assertEquals(0.0, runtime.body.state.value.pose.headingRad)
            assertEquals(ActionResult.BLOCKED, runtime.world.value.task.lastActionResult)
            assertEquals(0, runtime.world.value.task.stepIndex, "nothing ran, so no step is counted")
        } finally { runtime.close() }
    }

    /** canonical `mode=cancel` drops the rest of the task and leaves the STOP latch exactly as it was. */
    @Test fun aCanonicalCancelCancelsTheTaskWithoutLatchingStop() = runTest {
        // `cancel` is a v1.1-only mode: a v1-only contract refuses it as V11_DISABLED, which never reaches
        // cancelQueuedTask and would assert the wrong path. The provider is therefore explicit about V11.
        // cancel 之后仍要能执行一个单步动作：过去这一步由规则通道提供，现在由 provider 自己给出答案。
        val answers = ArrayDeque(listOf(
            """{"mode":"cancel","reason":"不做了"}""",
            """{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":10}}}""",
        ))
        val runtime = runtime(dev.mibot.core.brain.ProductSequenceProvider(contract(), { _: String ->
            if (answers.isEmpty()) """{"mode":"cancel","reason":"不做了"}""" else answers.removeFirst()
        }, sequences = dev.mibot.core.brain.CanonicalSequenceContract.V11))
        try {
            runtime.submit("先往前走，然后再说")!!.join()
            val task = runtime.world.value.task
            assertEquals(TaskPhase.CANCELLED, task.phase, "a cancel closes the task on its own axis")
            assertFalse(runtime.world.value.safety.motionStopLatch,
                "cancel is not an emergency: it must never produce or release the STOP latch")
            assertEquals(0.0, runtime.body.state.value.pose.xM, "a cancel carries no action, so nothing moved")
            assertEquals(dev.mibot.core.state.BrainFeedbackMode.NOOP, runtime.world.value.interaction.brainFeedback?.mode)
            // Nothing is locked: the next ordinary instruction still runs.
            runtime.submit("再来一步")!!.join()
            assertEquals(0.10, runtime.body.state.value.pose.xM, 0.005)
            assertEquals(TaskPhase.COMPLETED, runtime.world.value.task.phase)
        } finally { runtime.close() }
    }

    /**
     * The other half of the QA finding: with v1.1 switched off, a multi-step answer is **refused**, never
     * executed as its first step. The provider produces the refusal, and the Runtime's existing feedback
     * path turns it into `REJECTED` with no dispatch — so nothing moves and no step is ever counted.
     */
    @Test fun aMultiStepAnswerWithV11DisabledIsRefusedInsteadOfPartlyExecuted() = runTest {
        val answer = act(step("move_forward", """{"distance_cm":30}"""), step("rotate", """{"angle_deg":90}"""))
        val counting = CountingBody(MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true))
        val runtime = runtime(
            dev.mibot.core.brain.ProductSequenceProvider(contract(), { answer },
                sequences = dev.mibot.core.brain.CanonicalSequenceContract.DEFAULT),
            counting,
        )
        try {
            // Wording outside the deterministic motion grammar (the rule engine needs "前进/向右转 …" to
            // match), so this really reaches the Brain provider instead of the rule engine's own sequence.
            runtime.submit("往前挪三十厘米，然后掉头向右转九十度")!!.join()
            assertEquals(0, counting.moves, "a v1 contract must not execute a v1.1 answer's first step")
            assertEquals(0, counting.rotates)
            assertEquals(0.0, runtime.body.state.value.pose.xM, "nothing may move for a refused multi-step answer")
            assertEquals(dev.mibot.core.state.BrainFeedbackMode.REJECTED, runtime.world.value.interaction.brainFeedback?.mode)
            assertEquals(0, runtime.world.value.task.stepTotal, "no step was ever queued")
            assertTrue(!startedSteps(runtime).any { it?.contains("move") == true }, startedSteps(runtime).toString())
        } finally { runtime.close() }
    }

    /** Step announcements from the task axis, in order; the spoken progress lines are not steps. */
    private fun startedSteps(runtime: RobotRuntime): List<String?> =
        runtime.journal.events.value.filter { it.event == "TaskStepStarted" }.map { it.state }

    /**
     * A producer that hands over one ordered plan, which is what the Runtime consumes.
     *
     * It makes exactly the decision a v1.1 producer makes for a multi-step answer: the first step as
     * `nextAction`, the whole ordered list as `validationPlan`, and `intent = "canonical_sequence"` as the
     * declaration that this is a plan and not a repeated single-action proposal. Nothing else is stubbed —
     * the Runtime, its gates, the Skills and the body are the real ones.
     */
    private fun sequenceBrain(plan: List<Skill>, calls: java.util.concurrent.atomic.AtomicInteger? = null) =
        object : dev.mibot.core.brain.BrainProvider {
            override val name = "sequence-fixture"
            override val modelName: String? = null
            override suspend fun infer(request: dev.mibot.core.brain.BrainRequest) =
                dev.mibot.core.brain.BrainResult("sequence", plan, confidence = 1.0)
            override suspend fun nextDecision(request: dev.mibot.core.brain.BrainRequest): dev.mibot.core.brain.BrainDecision {
                // The proposal (step 0) is counted; the closing "nothing left to do" answer is not a proposal.
                if (request.step > 0) return dev.mibot.core.brain.BrainDecision(complete = true, confidence = 1.0)
                calls?.incrementAndGet()
                return dev.mibot.core.brain.BrainDecision(nextAction = plan.first(), confidence = 1.0,
                    validationPlan = plan, reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
            }
        }

    /** Counts the motion calls a plan really made, which is what distinguishes "ran" from "reported". */
    private class CountingBody(private val target: dev.mibot.core.body.BodyService) :
        dev.mibot.core.body.BodyService by target {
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

    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun act(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""

    private fun contract(): dev.mibot.core.brain.ProductBrainContract {
        fun read(name: String) = java.io.File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return dev.mibot.core.brain.ProductBrainContract(
            read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"), read("mibot_canonical_v1.gbnf"))
    }

    private fun TestScope.runtime(
        provider: dev.mibot.core.brain.BrainProvider? = null,
        body: dev.mibot.core.body.BodyService? = null,
    ): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val installed = body ?: MockBodyService(monotonicMs = clock, isSimulated = true)
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
        // 默认工厂：一个显式的测试 fixture 假模型（见 TextPlanBrain），而不是 MockBrainProvider ——
        // 后者只会答澄清，无法驱动这些"任务轴"用例。
        val router = if (provider == null) dev.mibot.core.brain.BrainRouter(TextPlanBrain(), timeoutMs = 1_000)
            else dev.mibot.core.brain.BrainRouter(provider, timeoutMs = 1_000)
        return RobotRuntime(backgroundScope, world, installed, router = router, monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }
}
