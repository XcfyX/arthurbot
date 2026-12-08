package dev.mibot.core.qa

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA ASSET — not a product change. End-to-end assertions for
 * `Brain answer (canonical v1.1) → RobotRuntime → MockBodyService → pose / task axis`.
 *
 * [dev.mibot.core.TaskExecutionTest] and [dev.mibot.core.StopDuringTaskTest] cover the same machinery
 * at component level (plan expansion, per-step progress, STOP at each stage). What they cannot show is
 * that one ordered answer actually *moves the simulated body* through every step and leaves the task
 * axis telling the truth. These tests are that missing link, written against the real Runtime and the
 * real payload parser rather than a test double.
 *
 * ## Two kinds of assertion live here
 *
 * - **[D4], [D5], [C1], [C2]** assert behaviour that is correct on every version and must never regress.
 * - **[D1], [D2], [D3]** used to pin the multi-step gap (`PIN CURRENT GAP`). The gap is closed: a
 *   `canonical_sequence` claim now runs every step in payload order, so these three assert the **executed**
 *   behaviour instead. The gap assertions were deleted rather than kept beside them, because a plan that
 *   silently stops executing is now a regression, not a pinned limitation — and the same tests that once
 *   proved "nothing moves" now prove "all of it moves".
 *
 * Everything is SOFTWARE_SIM: [MockBodyService] is the simulated body. Nothing here opens a device and
 * nothing here is hardware evidence.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QaRuntimeTaskEndToEndTest {
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun sequence(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""
    private fun action(skill: String, args: String = "{}") = """{"mode":"act","action":${step(skill, args)}}"""
    private val move20 = step("move_forward", """{"distance_cm":20}""")

    private fun contract(): ProductBrainContract {
        // The frozen v1 assets are the ones the App ships; a worktree without ../app fails here, not silently.
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    /**
     * A Runtime over the simulated body whose Brain answers with [provider].
     *
     * The simulated body must be connected and the clock must be the test scheduler's, exactly as
     * TaskExecutionTest does: an unconnected MockBody refuses motion, and a real clock never settles
     * inside a virtual-time test.
     */
    private fun TestScope.robot(provider: ProductSequenceProvider): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val body = MockBodyService(monotonicMs = clock, isSimulated = true)
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true)))
        return RobotRuntime(backgroundScope, world, body, BrainRouter(provider, timeoutMs = 1000), monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }

    /** A Runtime whose Brain answers [raw] with canonical v1.1 explicitly enabled. */
    private fun TestScope.robot(raw: String): RobotRuntime =
        robot(ProductSequenceProvider(contract(), { raw }, sequences = CanonicalSequenceContract.V11))

    /**
     * D1 — a two-step canonical answer really moves then turns, in that order, and the task axis counts
     * both steps.
     *
     * This is the end-to-end claim the whole v1.1 chain exists to make: the Brain declares one ordered plan
     * and the Runtime executes every step of it against the simulated body, reporting progress while it
     * goes. If wiring regresses to "run the first step only", the pose and the step count both break here.
     */
    @Test fun d1_multiStepAnswerMovesThenTurnsAndCompletesTheTask() = runTest {
        val r = robot(sequence(step("move_forward", """{"distance_cm":30}"""), step("rotate", """{"angle_deg":90}""")))
        r.submit("前进30再右转90")!!.join()
        runCurrent()
        assertEquals(.30, r.world.value.body.pose.xM, .02, "step 1 really moved the simulated body")
        assertEquals(-PI / 2, r.world.value.body.pose.headingRad, .06, "step 2 really turned it")
        assertEquals(2, r.world.value.task.stepTotal, "both steps were queued")
        assertEquals(2, r.world.value.task.stepIndex, "both steps finished")
        assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "rotate" })
        // A plan that ran is neither a refusal nor an emergency.
        assertFalse(r.world.value.safety.motionStopLatch, "running a plan never latches STOP")
        r.close()
    }

    /**
     * D2 — the payload's order is the executed order.
     *
     * Same two skills as D1, swapped. Turning first must land the body somewhere else entirely: D1 ends at
     * (x=+0.30, heading=0), this one ends heading right and away on the other axis. If the Runtime ever
     * reordered or de-duplicated steps, these two tests would agree — which is the failure this guards.
     */
    @Test fun d2_theExecutedOrderIsThePayloadOrder() = runTest {
        val r = robot(sequence(step("rotate", """{"angle_deg":90}"""), step("move_forward", """{"distance_cm":30}""")))
        r.submit("先右转90再前进30")!!.join()
        runCurrent()
        val pose = r.world.value.body.pose
        assertEquals(-PI / 2, pose.headingRad, .06, "the rotation ran first")
        assertTrue(abs(pose.xM - .30) > .02, "a right turn first must not travel along +x like D1 did")
        assertEquals(2, r.world.value.task.stepTotal)
        assertEquals(2, r.world.value.task.stepIndex)
        assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        r.close()
    }

    /**
     * D3 — STOP in the middle of a three-step plan stops the rest, and nothing moves afterwards.
     *
     * The strong assertion is the one that does not depend on how far the plan got before the stop landed:
     * the number of move steps started is identical immediately after STOP and after the turn has fully
     * joined. That is what "no late movement" means, and it is exactly what a cancelled-but-not-fenced
     * queue would violate.
     */
    @Test fun d3_stopMidSequenceLeavesNoLateMotion() = runTest {
        val r = robot(sequence(move20, move20, move20))
        r.submit("前进20前进20前进20")!!.let { turn ->
            runCurrent()
            assertTrue(r.stop(reason = "UserStop"))
            runCurrent()
            val movesAtStop = r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" }
            turn.join()
            runCurrent()
            assertEquals(movesAtStop,
                r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" },
                "no step may start after STOP: ${r.journal.events.value.map { "${it.event}/${it.state}" }}")
            assertTrue(movesAtStop < 3, "a stopped plan never runs all three steps, ran $movesAtStop")
        }
        assertTrue(r.world.value.safety.motionStopLatch, "STOP keeps its latch")
        assertEquals(BodyState.STOPPED, r.world.value.body.motionState)
        // STOP is a hard stop, so the path is bounded by how many steps got through before it landed.
        assertTrue(abs(r.world.value.body.pose.xM) < .60, "x=${r.world.value.body.pose.xM}")
        r.close()
    }

    /** D4 — a plan with an out-of-envelope step is refused whole: the valid first step must not escape. */
    @Test fun d4_anOutOfEnvelopeStepRefusesTheWholeSequence() = runTest {
        val r = robot(sequence(step("move_forward", """{"distance_cm":20}"""),
            step("move_forward", """{"distance_cm":150}""")))
        r.submit("非法序列")!!.join()
        runCurrent()
        assertEquals(0, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" },
            "no step of a refused plan may run: ${r.journal.events.value.map { "${it.event}/${it.state}" }}")
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertTrue(r.world.value.task.lastActionResult != ActionResult.SUCCESS,
            "a refused plan is never a success, got ${r.world.value.task.lastActionResult}")
        r.close()
    }

    /** D5 — the single-command path keeps its existing semantics: one action, one move, no second skill. */
    @Test fun d5_aSingleActionStillBehavesLikeOneCommand() = runTest {
        val r = robot(action("move_forward", """{"distance_cm":20}"""))
        r.submit("前进20")!!.join()
        runCurrent()
        assertEquals(.20, r.world.value.body.pose.xM, .02)
        assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state == "rotate" },
            "a single action never runs a second skill")
        r.close()
    }

    /**
     * C1 — canonical `mode=cancel` closes the task on the task axis and must **not** latch STOP: the
     * robot is not in an emergency, so movement stays available afterwards.
     */
    @Test fun c1_cancelClosesTheTaskWithoutLatchingStop() = runTest {
        val r = robot("""{"mode":"cancel","reason":"drop it"}""")
        r.submit("算了别做了")!!.join()
        runCurrent()
        assertEquals(TaskPhase.CANCELLED, r.world.value.task.phase)
        assertTrue(r.world.value.task.detail.orEmpty().startsWith("CANCELLED"),
            "the task says why it ended, detail=${r.world.value.task.detail}")
        assertFalse(r.world.value.safety.motionStopLatch, "a cancel is not an emergency")
        assertTrue(r.journal.events.value.any { it.event == "TaskCancelled" })
        assertTrue(r.journal.events.value.none { it.event == "SkillStarted" },
            "a cancel runs no skill: ${r.journal.events.value.map { it.event }}")
        assertEquals(0.0, r.world.value.body.pose.xM)
        r.close()
    }

    /**
     * C2 — STOP and cancel differ: a canonical `stop` step latches and blocks later motion, a `cancel`
     * answer does not. Read together with C1, this is the pair the runtime's own tests assert on the
     * task axis; here it is asserted through the Brain hop.
     */
    @Test fun c2_canonicalStopLatchesWhileCancelDoesNot() = runTest {
        // The input text must not itself be a STOP phrase: `submit` short-circuits a rule-matched "停"
        // before the Brain is asked, which would test the rule engine instead of the canonical hop.
        val stopper = robot("""{"mode":"act","action":{"skill":"stop","args":{}}}""")
        stopper.submit("就现在，立刻停下来吧")!!.join()
        runCurrent()
        assertTrue(stopper.world.value.safety.motionStopLatch, "canonical stop must latch")
        stopper.close()

        val canceller = robot("""{"mode":"cancel","reason":"drop it"}""")
        canceller.submit("别做了")!!.join()
        runCurrent()
        assertFalse(canceller.world.value.safety.motionStopLatch, "cancel must not latch")
        canceller.close()
    }
}
