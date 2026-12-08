package dev.mibot.core.qa

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BrainFeedback
import dev.mibot.core.state.BrainFeedbackMode
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA ASSET — not a product change. The task axis's terminal [TaskPhase] and its
 * [dev.mibot.core.state.TaskInfo.lastActionResult] are read by the interface, so a request the robot
 * **refused** must never read as `COMPLETED`, and a request it **answered** must never read as `FAILED`.
 *
 * The pair matters more than either field: `COMPLETED` next to a non-`SUCCESS` result is the combination
 * that shows a refused instruction as 已完成 on screen, and that is the exact regression this file
 * guards. It was introduced and then fixed in `c8841ff`, which moves every refusal path through
 * `markFailed`; nothing pinned the shape of that fix until now.
 *
 * ## Two things this file deliberately does differently from a component test
 *
 * 1. **Every refusal goes through the real Runtime and the real simulated body**, never a stub, so the
 *    assertions cover the same code a delivered build runs.
 * 2. **The budget-exhaustion case uses a *scripted* Brain provider, not `ProductSequenceProvider`.**
 *    The real provider answers at most one decision per turn (`request.step > 0` returns completion), so
 *    a turn driven by it can never reach `MAX_ACTIONS_PER_TURN`. A test written against the real provider
 *    would pass without ever exercising the budget branch — a false pass. The scripted provider proposes
 *    a new action on every round, which is the only way that branch is reachable.
 *
 * Everything is SOFTWARE_SIM: [MockBodyService] is the simulated body. Nothing here opens a device and
 * none of it is hardware evidence.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QaTaskPhaseConsistencyTest {
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun sequence(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""

    /** Emits an exact decision sequence, one per model round. Used where the real provider is too shy. */
    private class Scripted(private val decisions: List<BrainDecision>) : BrainProvider {
        override val name = "qa-scripted"
        override val modelName: String? = null
        private var next = 0
        override suspend fun infer(request: BrainRequest) =
            BrainResult("qa", listOfNotNull(nextDecision(request).nextAction), confidence = 1.0)
        override suspend fun nextDecision(request: BrainRequest) = decisions[next++.coerceAtMost(decisions.size - 1)]
    }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    private fun TestScope.robot(provider: BrainProvider): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val body = MockBodyService(monotonicMs = clock, isSimulated = true)
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true)))
        return RobotRuntime(backgroundScope, world, body, BrainRouter(provider, timeoutMs = 1_000), monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }

    private fun TestScope.robotAnswering(raw: String): RobotRuntime =
        robot(ProductSequenceProvider(contract(), { raw }, sequences = CanonicalSequenceContract.V11))

    private suspend fun TestScope.ask(runtime: RobotRuntime, text: String) {
        runtime.submit(text)!!.join()
        runCurrent()
    }

    /**
     * The invariant every case below leans on: a phase the interface shows as done may not sit next to a
     * result that says the request was refused. Checked as a helper so each test states both halves.
     */
    private fun assertNoContradiction(runtime: RobotRuntime) {
        val task = runtime.world.value.task
        assertFalse(task.phase == TaskPhase.COMPLETED && task.lastActionResult != ActionResult.SUCCESS,
            "a COMPLETED task must carry SUCCESS, got result=${task.lastActionResult} detail=${task.detail}")
    }

    /** A refused canonical proposal (unknown skill) is FAILED, counts nothing, and never moves the body. */
    @Test fun aRefusedProposalIsFailedAndMovesNothing() = runTest {
        val r = robotAnswering(sequence(step("unleash_chaos")))
        ask(r, "做点什么")
        val task = r.world.value.task
        assertEquals(TaskPhase.FAILED, task.phase)
        assertEquals(ActionResult.BLOCKED, task.lastActionResult)
        assertEquals(0, task.stepIndex)
        assertEquals(0, task.stepTotal)
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertEquals(0.0, r.world.value.body.pose.headingRad)
        assertNoContradiction(r)
        r.close()
    }

    /** An out-of-envelope step refuses the plan: FAILED, nothing counted, body still. */
    @Test fun anOutOfEnvelopeActionIsFailedAndMovesNothing() = runTest {
        val r = robotAnswering("""{"mode":"act","action":${step("move_forward", """{"distance_cm":150}""")}}""")
        ask(r, "往前走一米五")
        val task = r.world.value.task
        assertEquals(TaskPhase.FAILED, task.phase)
        assertEquals(ActionResult.BLOCKED, task.lastActionResult)
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertNoContradiction(r)
        r.close()
    }

    /**
     * An unimplemented capability is a refusal too, but its notice is a capability boundary rather than a
     * bad request. Either way it must not be reported as completed work.
     */
    @Test fun anUnsupportedCapabilityIsNotReportedAsCompletedWork() = runTest {
        val r = robotAnswering(sequence(step("look")))
        ask(r, "看看四周")
        val task = r.world.value.task
        assertEquals(TaskPhase.FAILED, task.phase)
        assertTrue(task.lastActionResult != ActionResult.SUCCESS, "an unsupported skill is never a success")
        assertEquals(0.0, r.world.value.body.pose.headingRad, "the robot did not try to look")
        assertNoContradiction(r)
        r.close()
    }

    /**
     * A pure answer (`reply`) is `COMPLETED`: the request **was** answered, nothing failed, and no step
     * exists. This is the control that stops the fix above from being "mark everything failed".
     */
    @Test fun aPureAnswerIsCompletedNotFailed() = runTest {
        val r = robotAnswering("""{"mode":"reply","say":"我在客厅的角落里。"}""")
        ask(r, "你在哪")
        val task = r.world.value.task
        assertEquals(TaskPhase.COMPLETED, task.phase)
        assertEquals(0, task.stepTotal, "an answered request queued no step")
        assertNull(task.lastActionResult, "nothing was attempted, so there is no action result")
        assertEquals(0.0, r.world.value.body.pose.xM)
        r.close()
    }

    /**
     * Budget exhaustion is FAILED. The provider here is **scripted on purpose**: `ProductSequenceProvider`
     * returns completion for `request.step > 0`, so a turn driven by the real provider can never reach
     * `MAX_ACTIONS_PER_TURN` and a test written against it would pass without exercising this branch.
     */
    @Test fun budgetExhaustionIsFailedNotCompleted() = runTest {
        val forever = Scripted(listOf(BrainDecision(nextAction = Skill.Move(0.01), confidence = 1.0,
            validationPlan = listOf(Skill.Move(0.01)), intent = "canonical_act")))
        val r = robot(forever)
        ask(r, "一直往前走")
        val task = r.world.value.task
        assertEquals(TaskPhase.FAILED, task.phase, "a bounded-out turn is not an answered one")
        assertTrue(task.lastActionResult != ActionResult.SUCCESS, "nothing may be reported as a success")
        assertTrue(task.detail.orEmpty().contains("Next-action limit"),
            "the refusal names the budget, detail=${task.detail}")
        assertNoContradiction(r)
        r.close()
    }

    /** An explicit model rejection is FAILED with no motion. */
    @Test fun anExplicitModelRejectionIsFailed() = runTest {
        val rejecting = Scripted(listOf(BrainDecision(complete = true, confidence = 1.0,
            intent = "capability_rejected",
            feedback = BrainFeedback(BrainFeedbackMode.REJECTED, "这个动作不在允许范围内。"))))
        val r = robot(rejecting)
        ask(r, "做点不允许的事")
        val task = r.world.value.task
        assertEquals(TaskPhase.FAILED, task.phase)
        assertEquals(0, task.stepTotal)
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertNoContradiction(r)
        r.close()
    }

    /** The positive control: a completed single action is `COMPLETED` + `SUCCESS` and really moved. */
    @Test fun aSuccessfulActionIsCompletedAndSuccess() = runTest {
        val r = robotAnswering("""{"mode":"act","action":${step("move_forward", """{"distance_cm":20}""")}}""")
        ask(r, "前进20")
        val task = r.world.value.task
        assertEquals(TaskPhase.COMPLETED, task.phase)
        assertEquals(ActionResult.SUCCESS, task.lastActionResult)
        assertEquals(.20, r.world.value.body.pose.xM, .02)
        r.close()
    }

    /**
     * `stepTotal` is **not** a liveness signal, by design.
     *
     * A single action really moves the body while `stepTotal` stays 0: one action is not a numbered task,
     * so no step axis is created for it. The interface must therefore read
     * [dev.mibot.core.state.BodyInfo.motionState] / `lastActionResult` to decide whether anything is
     * happening, never `stepTotal`. Pinned as a *pair* — motion happened **and** the counter is empty — so
     * the combination reads as intended behaviour rather than as a defect to "fix".
     */
    @Test fun aSingleActionMovesWhileStepTotalStaysZeroByDesign() = runTest {
        val r = robotAnswering("""{"mode":"act","action":${step("move_forward", """{"distance_cm":20}""")}}""")
        ask(r, "前进20")
        val task = r.world.value.task
        assertTrue(abs(r.world.value.body.pose.xM - .20) < .02,
            "the action really ran, x=${r.world.value.body.pose.xM}")
        assertEquals(ActionResult.SUCCESS, task.lastActionResult)
        assertEquals(0, task.stepTotal, "one action creates no step axis — UI must not read this to detect motion")
        assertEquals(0, task.stepIndex)
        assertTrue(r.journal.events.value.none { it.event == "TaskStepStarted" },
            "no step announcement exists for a single action")
        r.close()
    }
}
